package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import eu.europa.esig.dss.enumerations.DigestAlgorithm;
import eu.europa.esig.dss.enumerations.Indication;
import eu.europa.esig.dss.enumerations.TimestampType;
import eu.europa.esig.dss.model.DSSException;
import eu.europa.esig.dss.model.InMemoryDocument;
import eu.europa.esig.dss.model.TimestampBinary;
import eu.europa.esig.dss.model.x509.CertificateToken;
import eu.europa.esig.dss.service.tsp.OnlineTSPSource;
import eu.europa.esig.dss.simplecertificatereport.SimpleCertificateReport;
import eu.europa.esig.dss.spi.DSSUtils;
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder;
import org.bouncycastle.tsp.TimeStampToken;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Carimbo pedido à TSA local pelo mesmo {@code OnlineTSPSource} do DSS usado em produção. */
class DevTsaIT {

  private static LocalPki local;

  @BeforeAll
  static void startServers() throws Exception {
    local = LocalPki.start();
  }

  @AfterAll
  static void stopServers() {
    local.close();
  }

  private static TimestampToken requestTimestamp(DigestAlgorithm algorithm, byte[] data)
      throws Exception {
    OnlineTSPSource source = new OnlineTSPSource(local.tsaServer.tsaUri().toString());
    TimestampBinary binary =
        source.getTimeStampResponse(algorithm, DSSUtils.digest(algorithm, data));
    return new TimestampToken(binary.getBytes(), TimestampType.CONTENT_TIMESTAMP);
  }

  @ParameterizedTest
  @EnumSource(
      value = DigestAlgorithm.class,
      names = {"SHA256", "SHA384", "SHA512"})
  void timestampCoversTheDataAndIsSignedByTheTestTsa(DigestAlgorithm algorithm) throws Exception {
    byte[] data = "documento de teste".getBytes(StandardCharsets.UTF_8);

    TimestampToken token = requestTimestamp(algorithm, data);

    assertThat(token.matchData(new InMemoryDocument(data))).isTrue();
    assertThat(token.isMessageImprintDataIntact()).isTrue();
    assertThat(token.isSignedBy(new CertificateToken(local.pki.tsa().certificate()))).isTrue();
    assertThat(token.isSignatureIntact()).isTrue();
    assertThat(token.isSignedBy(new CertificateToken(local.pki.seal().certificate()))).isFalse();
  }

  @Test
  void timestampTokenPassesBouncyCastleValidationAgainstTheTsaCertificate() throws Exception {
    byte[] data = "outro documento".getBytes(StandardCharsets.UTF_8);
    OnlineTSPSource source = new OnlineTSPSource(local.tsaServer.tsaUri().toString());
    TimestampBinary binary =
        source.getTimeStampResponse(
            DigestAlgorithm.SHA256, DSSUtils.digest(DigestAlgorithm.SHA256, data));

    TimeStampToken token =
        new TimeStampToken(new org.bouncycastle.cms.CMSSignedData(binary.getBytes()));

    // Confere a assinatura, o ESSCertIDv2 do certificado e o uso estendido timeStamping
    token.validate(new JcaSimpleSignerInfoVerifierBuilder().build(local.pki.tsa().certificate()));
    assertThat(token.getTimeStampInfo().getPolicy().getId()).isEqualTo(DevTsa.POLICY_OID);
  }

  @Test
  void generationTimeComesFromTheInjectedClock() throws Exception {
    TimestampToken token = requestTimestamp(DigestAlgorithm.SHA256, new byte[] {1, 2, 3});

    assertThat(token.getGenerationTime()).isEqualTo(Date.from(local.clock.instant()));
  }

  @Test
  void timestampCarriesTheTsaCertificate() throws Exception {
    TimestampToken token = requestTimestamp(DigestAlgorithm.SHA256, new byte[] {4, 5, 6});

    assertThat(token.getCertificates())
        .contains(new CertificateToken(local.pki.tsa().certificate()));
  }

  @Test
  void tsaRejectsADigestOutsideTheAcceptedList() {
    OnlineTSPSource source = new OnlineTSPSource(local.tsaServer.tsaUri().toString());
    byte[] digest = DSSUtils.digest(DigestAlgorithm.SHA1, new byte[] {7});

    assertThatThrownBy(() -> source.getTimeStampResponse(DigestAlgorithm.SHA1, digest))
        .isInstanceOf(DSSException.class);
  }

  @Test
  void tsaCertificateChainsToTheTestRootWithTheServedCrl() {
    SimpleCertificateReport report =
        local.validateWithDss(local.pki.tsa().certificate()).getSimpleReport();
    String id = new CertificateToken(local.pki.tsa().certificate()).getDSSIdAsString();

    assertThat(report.getCertificateIndication(id)).isEqualTo(Indication.PASSED);
    assertThat(report.getCertificateRevocationDate(id)).isNull();
  }
}
