package io.github.okeimind.spikes.s1;

import static io.github.okeimind.spikes.s1.LongTermTest.assertIntactWithIntactTimestamp;
import static io.github.okeimind.spikes.s1.LongTermTest.indication;
import static io.github.okeimind.spikes.s1.LongTermTest.onlySignature;
import static io.github.okeimind.spikes.s1.LongTermTest.summary;
import static io.github.okeimind.spikes.s1.LongTermTest.writeSummary;
import static org.assertj.core.api.Assertions.assertThat;

import eu.europa.esig.dss.enumerations.Indication;
import eu.europa.esig.dss.enumerations.SignatureLevel;
import eu.europa.esig.dss.enumerations.SubIndication;
import eu.europa.esig.dss.validation.reports.Reports;
import io.github.okeimind.devtools.PkiOptions;
import io.github.okeimind.spikes.s1.signer.DigestSigner;
import java.nio.file.Path;
import java.security.cert.X509CRL;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Validação offline do B-LT depois do vencimento simulado do certificado de selo, com a política da
 * plataforma. O selo tem um dia de validade; o B-LT é feito dentro dela e validado dois dias
 * depois, com a LCR embutida ainda no prazo. Dois casos: a TSA vence junto com o selo (as duas
 * folhas do {@code okei-devtools} têm a mesma validade), e a TSA continua válida (validade da AC).
 */
class ExpiredSealTest {

  private static final Duration SEAL_VALIDITY = Duration.ofDays(1);

  @TempDir static Path tempShortTsa;
  @TempDir static Path tempLongTsa;

  private static Flow shortTsa;
  private static Flow longTsa;

  /** Resultado do fluxo de um caso: a AC, o B-LT e o instante da extensão. */
  private record Flow(SpikePki pki, byte[] lt, Instant ltTime) {

    Instant afterSealExpiry() {
      return ltTime.plus(Duration.ofDays(2));
    }
  }

  @BeforeAll
  static void sealExtendAndStopTheServers() throws Exception {
    shortTsa = run(SpikePki.start(tempShortTsa, SEAL_VALIDITY));
    longTsa = run(SpikePki.start(tempLongTsa, SEAL_VALIDITY, PkiOptions.DEFAULT_CA_VALIDITY));
  }

  private static Flow run(SpikePki pki) throws Exception {
    byte[] withManifest =
        S1Pades.appendManifest(S1Pades.preSeal(S1Pades.testDocument(pki.clock.instant())));
    pki.clock.advance(Duration.ofMinutes(10));
    DigestSigner signer = pki.sealSigner();
    byte[] sealed =
        S1Pades.seal(withManifest, signer.certificateChain(), pki.clock.instant(), signer::sign)
            .sealed();
    pki.clock.advance(Duration.ofMinutes(1));
    Instant ltTime = pki.clock.instant();
    byte[] lt =
        S1Pades.extend(
            sealed,
            SignatureLevel.PAdES_BASELINE_LT,
            ltTime,
            pki.tspSource(),
            pki.extensionVerifier());
    pki.stopServers();
    return new Flow(pki, lt, ltTime);
  }

  @AfterAll
  static void stopPki() {
    shortTsa.pki().close();
    longTsa.pki().close();
  }

  @Test
  void ltKeepsIntegrityAndTimestampOfflineAfterTheSealAndTheTsaExpire() throws Exception {
    Instant afterExpiry = shortTsa.afterSealExpiry();
    assertExpiredSealAndCrlInForce(shortTsa, afterExpiry);
    assertThat(shortTsa.pki().tsa.certificate().getNotAfter()).isBefore(Date.from(afterExpiry));

    Reports withinValidity =
        shortTsa
            .pki()
            .validateOffline(shortTsa.lt(), shortTsa.ltTime().plus(Duration.ofMinutes(5)));
    Reports reports = shortTsa.pki().validateOffline(shortTsa.lt(), afterExpiry);
    writeSummary(
        "validacao-selo-vencido-tsa-vencida.txt",
        summary("B-LT, offline, dentro da validade do selo, política da plataforma", withinValidity)
            + summary(
                "B-LT, offline, dois dias depois, selo e TSA vencidos, política da plataforma",
                reports));

    assertIntactWithIntactTimestamp(withinValidity);
    assertThat(indication(withinValidity)).isEqualTo(Indication.TOTAL_PASSED);
    assertIntactWithIntactTimestamp(reports);
    assertThat(reports.getDiagnosticData().getValidationDate()).isEqualTo(Date.from(afterExpiry));
    assertThat(indication(reports)).isEqualTo(Indication.INDETERMINATE);
    assertThat(reports.getSimpleReport().getSubIndication(onlySignature(reports).getId()))
        .isEqualTo(SubIndication.OUT_OF_BOUNDS_NOT_REVOKED);
  }

  @Test
  void ltKeepsIntegrityAndTimestampOfflineAfterTheSealExpiresWithTheTsaStillValid()
      throws Exception {
    Instant afterExpiry = longTsa.afterSealExpiry();
    assertExpiredSealAndCrlInForce(longTsa, afterExpiry);
    assertThat(longTsa.pki().tsa.certificate().getNotAfter()).isAfter(Date.from(afterExpiry));

    Reports reports = longTsa.pki().validateOffline(longTsa.lt(), afterExpiry);
    writeSummary(
        "validacao-selo-vencido-tsa-valida.txt",
        summary(
            "B-LT, offline, dois dias depois, selo vencido e TSA válida, política da plataforma",
            reports));

    assertIntactWithIntactTimestamp(reports);
    assertThat(reports.getDiagnosticData().getValidationDate()).isEqualTo(Date.from(afterExpiry));
    assertThat(indication(reports)).isEqualTo(Indication.TOTAL_PASSED);
  }

  private static void assertExpiredSealAndCrlInForce(Flow flow, Instant validationTime) {
    assertThat(flow.pki().pki.seal().certificate().getNotAfter())
        .isBefore(Date.from(validationTime));
    for (X509CRL crl : PdfInspection.dssCrls(flow.lt())) {
      assertThat(crl.getNextUpdate()).isAfter(Date.from(validationTime));
    }
  }
}
