package io.github.okeimind.spikes.s1;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import eu.europa.esig.dss.alert.SilentOnStatusAlert;
import eu.europa.esig.dss.alert.exception.AlertException;
import eu.europa.esig.dss.diagnostic.CertificateRevocationWrapper;
import eu.europa.esig.dss.diagnostic.SignatureWrapper;
import eu.europa.esig.dss.diagnostic.TimestampWrapper;
import eu.europa.esig.dss.enumerations.CertificateStatus;
import eu.europa.esig.dss.enumerations.CertificationPermission;
import eu.europa.esig.dss.enumerations.Indication;
import eu.europa.esig.dss.enumerations.RevocationReason;
import eu.europa.esig.dss.enumerations.SignatureLevel;
import eu.europa.esig.dss.enumerations.SubIndication;
import eu.europa.esig.dss.enumerations.TimestampType;
import eu.europa.esig.dss.jaxb.object.Message;
import eu.europa.esig.dss.simplereport.SimpleReport;
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier;
import eu.europa.esig.dss.validation.reports.Reports;
import io.github.okeimind.devtools.CrlPublisher;
import io.github.okeimind.devtools.DevPkiHttpServer;
import io.github.okeimind.devtools.DevTsa;
import io.github.okeimind.spikes.s1.signer.DigestSigner;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.security.auth.x500.X500Principal;
import org.bouncycastle.tsp.TimeStampToken;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Carimbo da TSA local, B-LT com a LCR local e B-LTA sobre o selo com /DocMDP P=1, validados
 * offline.
 *
 * <p>O fluxo roda uma vez, no {@code @BeforeAll}, e não lê arquivo de outra classe de teste:
 * documento de teste, pré-selo gravado, manifesto, selo, extensão para B-LT, o mesmo para o selo
 * revogado, extensão para B-LTA. Depois disso a TSA e a LCR param, e toda validação dos testes é
 * offline, com o instante de validação fixado a partir dos instantes do fluxo. Nenhum teste muda o
 * relógio do fluxo.
 */
class LongTermTest {

  private static final String AIA_OID = "1.3.6.1.5.5.7.1.1";
  private static final String AIA_ABSENT_WARNING = "The authority info access is not present!";

  @TempDir static Path temp;

  private static SpikePki pki;
  private static URI crlUri;
  private static URI tsaUri;
  private static byte[] sealed;
  private static byte[] lt;
  private static byte[] lta;
  private static byte[] revokedLt;
  private static Instant ltTime;
  private static Instant ltaTime;
  private static AlertException revokedExtensionError;

  @BeforeAll
  static void runTheFlowAndStopTheServers() throws Exception {
    pki = SpikePki.start(temp);
    crlUri = pki.crlBaseUri().resolve(CrlPublisher.INTERMEDIATE_CRL_PATH);
    tsaUri = pki.tsaUri();
    Path stored = temp.resolve("pre-selo.pdf");
    Files.write(
        stored,
        S1Pades.preSeal(S1Pades.testDocument(pki.clock.instant())),
        StandardOpenOption.CREATE_NEW);
    byte[] storedPreSeal = Files.readAllBytes(stored);
    byte[] withManifest = S1Pades.appendManifest(storedPreSeal);

    pki.clock.advance(Duration.ofMinutes(10));
    Instant sealTime = pki.clock.instant();
    DigestSigner signer = pki.sealSigner();
    sealed = S1Pades.seal(withManifest, signer.certificateChain(), sealTime, signer::sign).sealed();
    DigestSigner revokedSigner = pki.revokedSealSigner();
    byte[] revokedSealed =
        S1Pades.seal(withManifest, revokedSigner.certificateChain(), sealTime, revokedSigner::sign)
            .sealed();

    pki.clock.advance(Duration.ofMinutes(1));
    ltTime = pki.clock.instant();
    lt =
        S1Pades.extend(
            sealed,
            SignatureLevel.PAdES_BASELINE_LT,
            ltTime,
            pki.tspSource(),
            pki.extensionVerifier());

    // Com o verificador padrão, o DSS recusa estender um selo revogado. Para examinar o B-LT do
    // selo revogado, o alerta de certificado revogado fica silencioso só nesta extensão.
    try {
      S1Pades.extend(
          revokedSealed,
          SignatureLevel.PAdES_BASELINE_LT,
          ltTime,
          pki.tspSource(),
          pki.extensionVerifier());
    } catch (AlertException e) {
      revokedExtensionError = e;
    }
    CommonCertificateVerifier acceptsRevoked = pki.extensionVerifier();
    acceptsRevoked.setAlertOnRevokedCertificate(new SilentOnStatusAlert());
    revokedLt =
        S1Pades.extend(
            revokedSealed,
            SignatureLevel.PAdES_BASELINE_LT,
            ltTime,
            pki.tspSource(),
            acceptsRevoked);

    pki.clock.advance(Duration.ofMinutes(1));
    ltaTime = pki.clock.instant();
    lta =
        S1Pades.extend(
            lt,
            SignatureLevel.PAdES_BASELINE_LTA,
            ltaTime,
            pki.tspSource(),
            pki.extensionVerifier());

    pki.stopServers();

    Path out = SpikeOutput.dir();
    Files.write(out.resolve("selado-lt.pdf"), lt);
    Files.write(out.resolve("selado-lta.pdf"), lta);
    Files.writeString(out.resolve("pre-selo-lt.sha256"), S1Pades.sha256Hex(storedPreSeal) + "\n");
  }

  @AfterAll
  static void stopPki() {
    pki.close();
  }

  /** Instante de validação padrão: cinco minutos depois do B-LTA. */
  private static Instant shortlyAfter() {
    return ltaTime.plus(Duration.ofMinutes(5));
  }

  @Test
  void serversAreStoppedBeforeTheOfflineValidation() {
    try (HttpClient client = HttpClient.newHttpClient()) {
      assertThatThrownBy(() ->
              client.send(
                  HttpRequest.newBuilder(crlUri).GET().build(),
                  HttpResponse.BodyHandlers.discarding()))
          .isInstanceOf(IOException.class);
      assertThatThrownBy(() ->
              client.send(
                  HttpRequest.newBuilder(tsaUri).POST(HttpRequest.BodyPublishers.noBody()).build(),
                  HttpResponse.BodyHandlers.discarding()))
          .isInstanceOf(IOException.class);
    }
    CommonCertificateVerifier offline = pki.offlineVerifier();
    assertThat(offline.getCrlSource()).isNull();
    assertThat(offline.getOcspSource()).isNull();
    assertThat(offline.getAIASource()).isNull();
    assertThat(offline.getAdjunctCertSources().getNumberOfCertificates()).isZero();
    assertThat(offline.getTrustedCertSources().getNumberOfCertificates()).isEqualTo(1);
  }

  @Test
  void ltCarriesTheSignatureTimestampAndTheDssDictionaryWithCertificatesAndCrls() {
    assertThat(PdfInspection.hasDssDictionary(sealed)).isFalse();
    assertThat(PdfInspection.hasDssDictionary(lt)).isTrue();
    assertThat(isPrefix(sealed, lt)).as("o selado é prefixo do B-LT").isTrue();

    List<X509Certificate> certificates = PdfInspection.dssCertificates(lt);
    assertThat(certificates)
        .contains(
            pki.pki.seal().certificate(),
            pki.pki.intermediate().certificate(),
            pki.tsa.certificate());
    assertThat(PdfInspection.dssCrls(lt))
        .extracting(X509CRL::getIssuerX500Principal)
        .contains(
            pki.pki.root().certificate().getSubjectX500Principal(),
            pki.pki.intermediate().certificate().getSubjectX500Principal());

    List<TimeStampToken> timestamps = PdfInspection.documentTimestamps(lt);
    assertThat(timestamps).hasSize(1);
    TimeStampToken token = timestamps.getFirst();
    assertThat(token.getTimeStampInfo().getPolicy().getId()).isEqualTo(DevTsa.POLICY_OID);
    assertThat(token.getCertificates().getMatches(null))
        .as("o carimbo traz o certificado da TSA, pedido com certReq")
        .anyMatch(
            holder -> holder.getSerialNumber().equals(pki.tsa.certificate().getSerialNumber()));

    SignatureWrapper signature = onlySignature(pki.validateOffline(lt, shortlyAfter()));
    assertThat(signature.getSignatureFormat()).isEqualTo(SignatureLevel.PAdES_BASELINE_LT);
    assertThat(signature.getTimestampListByType(TimestampType.DOCUMENT_TIMESTAMP)).hasSize(1);
  }

  @Test
  void timestampGenerationTimeIsTheInjectedClockAndValidationTimeIsTheOneSet() {
    Instant validationTime = shortlyAfter();
    Reports reports = pki.validateOffline(lt, validationTime);

    assertThat(PdfInspection.documentTimestamps(lt).getFirst().getTimeStampInfo().getGenTime())
        .isEqualTo(Date.from(ltTime));
    assertThat(onlySignature(reports).getTimestampList().getFirst().getProductionTime())
        .isEqualTo(Date.from(ltTime));
    assertThat(reports.getDiagnosticData().getValidationDate())
        .isEqualTo(Date.from(validationTime));
  }

  @Test
  void ltPassesOfflineWithEmbeddedDataAndTheSameFileWithoutThemDoesNot() throws Exception {
    // Controle negativo: a revisão anterior ao dicionário /DSS do mesmo arquivo. Tem o selo e o
    // carimbo, sem certificados nem LCRs embutidos.
    List<Integer> revisions = PdfInspection.revisionLengths(lt);
    byte[] withoutDss = Arrays.copyOf(lt, revisions.get(revisions.size() - 2));
    assertThat(withoutDss.length).isGreaterThan(sealed.length);
    assertThat(PdfInspection.hasDssDictionary(withoutDss)).isFalse();
    assertThat(PdfInspection.documentTimestamps(withoutDss)).hasSize(1);

    Reports embedded = pki.validateOffline(lt, shortlyAfter());
    Reports stripped = pki.validateOffline(withoutDss, shortlyAfter());
    Reports bLevel = pki.validateOffline(sealed, shortlyAfter());
    writeSummary(
        "validacao-offline.txt",
        summary("B-LT, offline, política da plataforma", embedded)
            + summary("B-LT sem a revisão do /DSS (B-T), offline, política da plataforma", stripped)
            + summary("selo B-B, offline, política da plataforma", bLevel));

    SignatureWrapper signature = onlySignature(embedded);
    assertIntactWithIntactTimestamp(embedded);
    assertThat(embedded.getSimpleReport().getIndication(signature.getId()))
        .isEqualTo(Indication.TOTAL_PASSED);

    SignatureWrapper strippedSignature = onlySignature(stripped);
    assertThat(strippedSignature.isSignatureIntact()).isTrue();
    assertThat(stripped.getSimpleReport().getIndication(strippedSignature.getId()))
        .isNotEqualTo(Indication.TOTAL_PASSED)
        .isEqualTo(Indication.INDETERMINATE);
    assertThat(bLevel.getSimpleReport().getIndication(onlySignature(bLevel).getId()))
        .isEqualTo(Indication.INDETERMINATE);
  }

  @Test
  void ltaExtensionKeepsTheDocMdpSealIntactAndThePreviousRevisionAsPrefix() {
    assertThat(isPrefix(lt, lta)).as("o B-LT é prefixo do B-LTA").isTrue();
    assertThat(isPrefix(sealed, lta)).isTrue();
    assertThat(PdfInspection.docMdpPermission(lta)).hasValue(1);
    assertThat(PdfInspection.documentTimestamps(lta)).hasSize(2);

    Reports reports = pki.validateOffline(lta, shortlyAfter());
    SignatureWrapper signature = onlySignature(reports);
    assertThat(signature.getSignatureFormat()).isEqualTo(SignatureLevel.PAdES_BASELINE_LTA);
    assertThat(signature.getPDFRevision().getDocMDPPermissions())
        .isEqualTo(CertificationPermission.NO_CHANGE_PERMITTED);
    assertThat(signature.getPDFRevision().getPdfUndefinedChanges()).isEmpty();
    assertThat(warnings(reports, signature.getId())).noneMatch(m -> m.contains("/DocMDP"));
    assertIntactWithIntactTimestamp(reports);
    assertThat(reports.getSimpleReport().getIndication(signature.getId()))
        .isEqualTo(Indication.TOTAL_PASSED);
  }

  @Test
  void ltAndLtaTriggerNoneOfThePdfChangeConstraintsOfThePlatformPolicy() throws Exception {
    Reports ltReports = pki.validateOffline(lt, shortlyAfter());
    Reports ltaReports = pki.validateOffline(lta, shortlyAfter());
    writeSummary(
        "validacao-politica-plataforma.txt",
        summary("B-LT, offline, política da plataforma", ltReports)
            + summary("B-LTA, offline, política da plataforma", ltaReports));

    for (Reports reports : List.of(ltReports, ltaReports)) {
      SignatureWrapper signature = onlySignature(reports);
      assertThat(errors(reports, signature.getId())).isEmpty();
      assertThat(warnings(reports, signature.getId())).containsExactly(AIA_ABSENT_WARNING);
      assertThat(signature.getPDFRevision().getPdfUndefinedChanges()).isEmpty();
      assertThat(signature.getPDFRevision().getPdfAnnotationChanges()).isEmpty();
      for (TimestampWrapper timestamp : signature.getTimestampList()) {
        assertThat(errors(reports, timestamp.getId())).isEmpty();
        assertThat(reports.getSimpleReport().getIndication(timestamp.getId()))
            .isEqualTo(Indication.PASSED);
      }
      assertThat(indication(reports)).isEqualTo(Indication.TOTAL_PASSED);
    }
  }

  @Test
  void annotationContentAndPageChangesAfterTheSealFailWithFormatFailure() throws Exception {
    byte[] annotatedLt = PdfInspection.addTextAnnotationIncrementally(lt);
    byte[] annotatedLta = PdfInspection.addTextAnnotationIncrementally(lta);
    byte[] contentChangedLta = PdfInspection.changePageContentIncrementally(lta);
    byte[] pageAddedLta = PdfInspection.addPageIncrementally(lta);
    assertThat(PdfInspection.pageText(contentChangedLta, 0))
        .contains("Texto acrescentado depois do selo");
    assertThat(PdfInspection.annotationCount(contentChangedLta, 0))
        .isEqualTo(PdfInspection.annotationCount(lta, 0));
    assertThat(PdfInspection.pageCount(pageAddedLta)).isEqualTo(PdfInspection.pageCount(lta) + 1);
    Files.write(SpikeOutput.dir().resolve("selado-lta-com-anotacao.pdf"), annotatedLta);

    Map<String, byte[]> changes = new LinkedHashMap<>();
    changes.put("B-LT com anotação depois", annotatedLt);
    changes.put(
        "B-LT com conteúdo da página mudado depois",
        PdfInspection.changePageContentIncrementally(lt));
    changes.put("B-LT com página acrescentada depois", PdfInspection.addPageIncrementally(lt));
    changes.put("B-LTA com anotação depois", annotatedLta);
    changes.put("B-LTA com conteúdo da página mudado depois", contentChangedLta);
    changes.put("B-LTA com página acrescentada depois", pageAddedLta);
    StringBuilder text = new StringBuilder();
    for (Map.Entry<String, byte[]> change : changes.entrySet()) {
      Reports reports = pki.validateOffline(change.getValue(), shortlyAfter());
      text.append(summary(change.getKey() + ", offline, política da plataforma", reports));
      SignatureWrapper signature = onlySignature(reports);
      assertThat(signature.isSignatureIntact())
          .as("%s: a revisão assinada continua íntegra", change.getKey())
          .isTrue();
      assertThat(indication(reports)).as(change.getKey()).isEqualTo(Indication.TOTAL_FAILED);
      assertThat(reports.getSimpleReport().getSubIndication(signature.getId()))
          .as(change.getKey())
          .isEqualTo(SubIndication.FORMAT_FAILURE);
    }

    // Controle: com a política padrão do DSS, a anotação depois do B-LTA sai como aviso.
    Reports defaultAnnotatedLta =
        pki.validateOfflineWithDssDefaultPolicy(annotatedLta, shortlyAfter());
    text.append(
        summary("B-LTA com anotação depois, offline, política padrão do DSS", defaultAnnotatedLta));
    writeSummary("validacao-alteracoes.txt", text.toString());
    assertThat(indication(defaultAnnotatedLta)).isEqualTo(Indication.TOTAL_PASSED);
    assertThat(warnings(defaultAnnotatedLta, onlySignature(defaultAnnotatedLta).getId()))
        .anyMatch(m -> m.contains("/DocMDP"));
  }

  @Test
  void ltStillPassesOfflineEightDaysLaterAfterTheCrlNextUpdate() throws Exception {
    Instant eightDaysLater = ltTime.plus(Duration.ofDays(8));
    for (X509CRL crl : PdfInspection.dssCrls(lt)) {
      assertThat(crl.getNextUpdate()).isBefore(Date.from(eightDaysLater));
    }

    Reports reports = pki.validateOffline(lt, eightDaysLater);
    writeSummary(
        "validacao-mais-8-dias.txt",
        summary("B-LT, offline, 8 dias depois do carimbo, política da plataforma", reports));

    assertIntactWithIntactTimestamp(reports);
    assertThat(indication(reports)).isEqualTo(Indication.TOTAL_PASSED);
  }

  @Test
  void certificatesHaveNoAiaAndTheChainComesFromThePdf() {
    for (X509Certificate certificate : pki.pki.allCertificates()) {
      assertThat(certificate.getExtensionValue(AIA_OID))
          .as("AIA em %s", certificate.getSubjectX500Principal())
          .isNull();
    }
    // O selo B-B não tem carimbo nem /DSS: a intermediária só pode vir da cadeia gravada no CMS
    // pelo setCertificateChain, porque a validação offline não tem AIA nem certificado auxiliar.
    SignatureWrapper bLevel = onlySignature(pki.validateOffline(sealed, shortlyAfter()));
    assertThat(bLevel.getCertificateChain())
        .extracting(certificate -> certificate.getCommonName())
        .containsExactly("Selo TESTE", "AC Intermediária TESTE", "AC Raiz TESTE");
    SignatureWrapper signature = onlySignature(pki.validateOffline(lt, shortlyAfter()));
    assertThat(signature.getCertificateChain())
        .extracting(certificate -> certificate.getCommonName())
        .containsExactly("Selo TESTE", "AC Intermediária TESTE", "AC Raiz TESTE");
  }

  @Test
  void revokedSealLtShowsTheRevocationAndIsNotAccepted() throws Exception {
    assertThat(revokedExtensionError)
        .as("o verificador padrão recusa estender o selo revogado")
        .isNotNull();
    assertThat(revokedExtensionError.getMessage()).contains("revoked");

    Reports reports = pki.validateOffline(revokedLt, shortlyAfter());
    writeSummary(
        "validacao-selo-revogado.txt",
        summary("B-LT do selo revogado, offline, política da plataforma", reports));

    SignatureWrapper signature = onlySignature(reports);
    assertThat(signature.getSigningCertificate().getCommonName()).isEqualTo("Selo Revogado TESTE");
    List<CertificateRevocationWrapper> revocations =
        signature.getSigningCertificate().getCertificateRevocationData();
    assertThat(revocations).isNotEmpty();
    CertificateRevocationWrapper revocation = revocations.getFirst();
    assertThat(revocation.getStatus()).isEqualTo(CertificateStatus.REVOKED);
    assertThat(revocation.getReason()).isEqualTo(RevocationReason.KEY_COMPROMISE);
    assertThat(revocation.getRevocationDate())
        .isEqualTo(pki.pki.revokedSeal().certificate().getNotBefore());
    assertThat(indication(reports)).isNotEqualTo(Indication.TOTAL_PASSED);
  }

  @Test
  void crlNumbersGrowPerIssuerAfterThePublisherRestarts() throws Exception {
    Map<X500Principal, BigInteger> embedded = maxCrlNumberByIssuer(PdfInspection.dssCrls(lta));
    X500Principal root = pki.pki.root().certificate().getSubjectX500Principal();
    X500Principal intermediate = pki.pki.intermediate().certificate().getSubjectX500Principal();
    assertThat(embedded).containsKeys(root, intermediate);

    // Reinício do publicador: novo CrlPublisher, com o relógio depois do B-LTA, servido na mesma
    // porta gravada nos certificados.
    SimulatedClock restartClock = new SimulatedClock(ltaTime.plus(Duration.ofMinutes(1)));
    CrlPublisher restarted = new CrlPublisher(pki.pki, restartClock);
    try (DevPkiHttpServer server = DevPkiHttpServer.bind(pki.crlBaseUri().getPort())) {
      server.startCrls(restarted);
      X509CRL servedRoot = fetchCrl(pki.crlBaseUri().resolve(CrlPublisher.ROOT_CRL_PATH));
      X509CRL servedIntermediate =
          fetchCrl(pki.crlBaseUri().resolve(CrlPublisher.INTERMEDIATE_CRL_PATH));
      writeSummary(
          "lcr-numeros.txt",
          "LCR da raiz: embutida "
              + embedded.get(root)
              + ", servida depois do reinício "
              + PdfInspection.crlNumber(servedRoot).orElse(null)
              + "\nLCR da intermediária: embutida "
              + embedded.get(intermediate)
              + ", servida depois do reinício "
              + PdfInspection.crlNumber(servedIntermediate).orElse(null)
              + "\n");

      assertThat(PdfInspection.crlNumber(servedRoot))
          .hasValueSatisfying(number -> assertThat(number).isGreaterThan(embedded.get(root)));
      assertThat(PdfInspection.crlNumber(servedIntermediate))
          .hasValueSatisfying(
              number -> assertThat(number).isGreaterThan(embedded.get(intermediate)));
    }
  }

  private static Map<X500Principal, BigInteger> maxCrlNumberByIssuer(List<X509CRL> crls) {
    for (X509CRL crl : crls) {
      assertThat(PdfInspection.crlNumber(crl)).as("cRLNumber na LCR embutida").isPresent();
    }
    return crls.stream()
        .collect(
            Collectors.toMap(
                X509CRL::getIssuerX500Principal,
                crl -> PdfInspection.crlNumber(crl).orElseThrow(),
                BigInteger::max));
  }

  private static X509CRL fetchCrl(URI uri) throws Exception {
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<byte[]> response =
          client.send(
              HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
      assertThat(response.statusCode()).isEqualTo(200);
      return (X509CRL)
          CertificateFactory.getInstance("X.509")
              .generateCRL(new ByteArrayInputStream(response.body()));
    }
  }

  static void assertIntactWithIntactTimestamp(Reports reports) {
    SignatureWrapper signature = onlySignature(reports);
    assertThat(signature.isSignatureIntact()).as("assinatura criptográfica").isTrue();
    assertThat(signature.isSignatureValid()).isTrue();
    assertThat(signature.getMessageDigest().isDataIntact()).as("resumo do ByteRange").isTrue();
    assertThat(signature.getPDFRevision().isSignatureByteRangeValid()).isTrue();
    assertThat(signature.getTimestampList()).isNotEmpty();
    for (TimestampWrapper timestamp : signature.getTimestampList()) {
      assertThat(timestamp.isMessageImprintDataFound()).isTrue();
      assertThat(timestamp.isMessageImprintDataIntact()).as("dados do carimbo").isTrue();
      assertThat(timestamp.isSignatureIntact()).as("assinatura do carimbo").isTrue();
    }
  }

  static boolean isPrefix(byte[] prefix, byte[] whole) {
    return whole.length > prefix.length
        && Arrays.equals(prefix, 0, prefix.length, whole, 0, prefix.length);
  }

  static SignatureWrapper onlySignature(Reports reports) {
    assertThat(reports.getDiagnosticData().getSignatures()).hasSize(1);
    return reports.getDiagnosticData().getSignatures().getFirst();
  }

  static Indication indication(Reports reports) {
    return reports.getSimpleReport().getIndication(onlySignature(reports).getId());
  }

  private static List<String> warnings(Reports reports, String id) {
    return reports.getSimpleReport().getAdESValidationWarnings(id).stream()
        .map(Message::getValue)
        .toList();
  }

  private static List<String> errors(Reports reports, String id) {
    return reports.getSimpleReport().getAdESValidationErrors(id).stream()
        .map(Message::getValue)
        .toList();
  }

  static void writeSummary(String file, String content) throws IOException {
    Files.writeString(SpikeOutput.dir().resolve(file), content, StandardCharsets.UTF_8);
  }

  /**
   * Resumo textual da validação: assinatura, revisão e carimbos, sem caminho local nem dado de
   * certificado além do titular.
   */
  static String summary(String label, Reports reports) {
    SimpleReport simple = reports.getSimpleReport();
    SignatureWrapper signature = onlySignature(reports);
    String id = signature.getId();
    StringBuilder text =
        new StringBuilder()
            .append("## ")
            .append(label)
            .append('\n')
            .append("formato: ")
            .append(signature.getSignatureFormat())
            .append('\n')
            .append("indicação: ")
            .append(simple.getIndication(id))
            .append('\n')
            .append("subindicação: ")
            .append(simple.getSubIndication(id))
            .append('\n')
            .append("erros: ")
            .append(messages(simple.getAdESValidationErrors(id)))
            .append('\n')
            .append("avisos: ")
            .append(messages(simple.getAdESValidationWarnings(id)))
            .append('\n')
            .append("assinatura criptográfica íntegra: ")
            .append(signature.isSignatureIntact())
            .append('\n')
            .append("resumo do ByteRange íntegro: ")
            .append(signature.getMessageDigest().isDataIntact())
            .append('\n')
            .append("/DocMDP: ")
            .append(signature.getPDFRevision().getDocMDPPermissions())
            .append('\n')
            .append("alteração de objetos depois da assinatura: ")
            .append(signature.getPDFRevision().arePdfObjectModificationsDetected())
            .append('\n')
            .append("certificado de selo: ")
            .append(signature.getSigningCertificate().getCommonName())
            .append('\n');
    for (TimestampWrapper timestamp : signature.getTimestampList()) {
      text.append("carimbo ")
          .append(timestamp.getType())
          .append(": indicação ")
          .append(simple.getIndication(timestamp.getId()))
          .append(", subindicação ")
          .append(simple.getSubIndication(timestamp.getId()))
          .append(", dados íntegros ")
          .append(timestamp.isMessageImprintDataIntact())
          .append(", assinatura íntegra ")
          .append(timestamp.isSignatureIntact())
          .append(", erros: ")
          .append(messages(simple.getAdESValidationErrors(timestamp.getId())))
          .append('\n');
    }
    return text.append('\n').toString();
  }

  private static String messages(List<Message> messages) {
    return messages.isEmpty()
        ? "nenhum"
        : messages.stream().map(Message::getValue).collect(Collectors.joining("; "));
  }
}
