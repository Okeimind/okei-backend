package io.github.okeimind.spikes.s1;

import eu.europa.esig.dss.model.InMemoryDocument;
import eu.europa.esig.dss.model.x509.CertificateToken;
import eu.europa.esig.dss.service.crl.OnlineCRLSource;
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader;
import eu.europa.esig.dss.service.tsp.OnlineTSPSource;
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier;
import eu.europa.esig.dss.spi.x509.CommonCertificateSource;
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource;
import eu.europa.esig.dss.spi.x509.tsp.TSPSource;
import eu.europa.esig.dss.validation.SignedDocumentValidator;
import eu.europa.esig.dss.validation.reports.Reports;
import io.github.okeimind.devtools.CrlPublisher;
import io.github.okeimind.devtools.DevPkiHttpServer;
import io.github.okeimind.devtools.DevTsa;
import io.github.okeimind.devtools.IssuedCertificate;
import io.github.okeimind.devtools.PkiOptions;
import io.github.okeimind.devtools.PkiStore;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.devtools.TestPkiGenerator;
import io.github.okeimind.spikes.s1.signer.DigestSigner;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;

/**
 * AC de teste do okei-devtools para o spike: material gravado por {@link PkiStore} num diretório
 * temporário, LCR e TSA servidas em portas livres do loopback e relógio simulado. O assinante abre
 * o {@code .p12} gravado; o TrustStore da validação é só a raiz de teste.
 *
 * <p>O relógio simulado parte de duas horas antes da hora real, por dois motivos. O primeiro é o
 * DSS 6.5.1: ao estender para B-LT e B-LTA, o {@code PAdESService} coleta os dados de validação com
 * o {@code PDFDocumentAnalyzer}, cujo instante de validação é a hora real ({@code new Date()} no
 * {@code DefaultDocumentAnalyzer.getValidationTime}) e não pode ser trocado pela API do serviço.
 * Certificados, LCRs e carimbos precisam estar válidos e no passado em relação à hora real. O
 * segundo é a verificação manual: os PDFs gravados em {@code target/s1-output/} são abertos no
 * Adobe Reader no mesmo dia e precisam de certificados dentro da validade. Nenhuma asserção usa a
 * hora real: os testes usam o relógio simulado e fixam o instante de validação do DSS.
 */
final class SpikePki implements AutoCloseable {

  private static final String DEFAULT_POLICY = "/policy/constraint.xml";
  private static final String PLATFORM_POLICY = "/pades/validation-policy.xml";

  /**
   * Restrições de alteração de PDF que a política da plataforma passa de WARN para FAIL, nas
   * restrições da assinatura e nas do carimbo.
   */
  static final List<String> FAILING_PDF_CONSTRAINTS =
      List.of("DocMDP", "FieldMDP", "SigFieldLock", "UndefinedChanges", "ByteRangeCollision");

  final SimulatedClock clock;
  final TestPki pki;

  /** Certificado da TSA em uso: o do {@code okei-devtools} ou o de validade própria. */
  final IssuedCertificate tsa;

  final Path pkiDir;
  private final DevPkiHttpServer crlServer;
  private final DevPkiHttpServer tsaServer;

  private SpikePki(
      SimulatedClock clock,
      TestPki pki,
      IssuedCertificate tsa,
      Path pkiDir,
      DevPkiHttpServer crlServer,
      DevPkiHttpServer tsaServer) {
    this.clock = clock;
    this.pki = pki;
    this.tsa = tsa;
    this.pkiDir = pkiDir;
    this.crlServer = crlServer;
    this.tsaServer = tsaServer;
  }

  /** Gera a AC com as validades padrão, duas horas antes da hora real. */
  static SpikePki start(Path dir) throws IOException {
    return start(dir, PkiOptions.DEFAULT_LEAF_VALIDITY);
  }

  /**
   * Gera a AC duas horas antes da hora real, com o relógio parado nesse ponto, e sobe a LCR e a TSA
   * no loopback com o mesmo relógio.
   *
   * @param leafValidity validade do selo e da TSA; curta para simular o vencimento
   */
  static SpikePki start(Path dir, Duration leafValidity) throws IOException {
    return start(dir, leafValidity, leafValidity);
  }

  /**
   * Como {@link #start(Path, Duration)}, com a validade da TSA separada da do selo. Quando as duas
   * diferem, a TSA usa um certificado emitido aqui pela intermediária de teste, com o mesmo perfil
   * do {@code okei-devtools} (uso estendido {@code timeStamping} e LCR da intermediária), porque o
   * {@code PkiOptions} tem uma só validade para as folhas.
   */
  static SpikePki start(Path dir, Duration leafValidity, Duration tsaValidity) throws IOException {
    SimulatedClock clock =
        new SimulatedClock(
            Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofHours(2)));
    DevPkiHttpServer crlServer = DevPkiHttpServer.bind(0);
    DevPkiHttpServer tsaServer = null;
    try {
      TestPki pki =
          TestPkiGenerator.generate(
              new PkiOptions(
                  clock, crlServer.baseUri(), PkiOptions.DEFAULT_CA_VALIDITY, leafValidity));
      IssuedCertificate tsa =
          tsaValidity.equals(leafValidity)
              ? pki.tsa()
              : TsaCertificates.issue(pki, clock.instant(), tsaValidity);
      CrlPublisher crls = new CrlPublisher(pki, clock);
      crlServer.startCrls(crls);
      tsaServer = DevPkiHttpServer.startTsa(0, new DevTsa(tsa, pki.chainOf(tsa), clock));
      Path pkiDir = dir.resolve("pki");
      PkiStore.write(pki, crls, pkiDir);
      return new SpikePki(clock, pki, tsa, pkiDir, crlServer, tsaServer);
    } catch (IOException | RuntimeException e) {
      crlServer.close();
      if (tsaServer != null) {
        tsaServer.close();
      }
      throw e;
    }
  }

  /** Assinante aberto a partir do {@code seal.p12} gravado. */
  DigestSigner sealSigner() throws IOException {
    return signer(PkiStore.SEAL_PKCS12, PkiStore.SEAL_ALIAS);
  }

  /** Assinante aberto a partir do {@code seal-revoked.p12} gravado. */
  DigestSigner revokedSealSigner() throws IOException {
    return signer(PkiStore.REVOKED_SEAL_PKCS12, PkiStore.REVOKED_SEAL_ALIAS);
  }

  private DigestSigner signer(String file, String alias) throws IOException {
    char[] password =
        Files.readString(pkiDir.resolve(PkiStore.PASSWORD_FILE), StandardCharsets.UTF_8)
            .strip()
            .toCharArray();
    try (InputStream in = Files.newInputStream(pkiDir.resolve(file))) {
      return DigestSigner.fromPkcs12(in, password, alias);
    }
  }

  /** Endereço base do servidor de LCR, o mesmo gravado nos certificados. */
  URI crlBaseUri() {
    return crlServer.baseUri();
  }

  /** Endereço da TSA local. */
  URI tsaUri() {
    return tsaServer.tsaUri();
  }

  /** Fonte de carimbo do DSS apontada para a TSA local. Pede o carimbo com {@code certReq}. */
  TSPSource tspSource() {
    return new OnlineTSPSource(tsaServer.tsaUri().toString());
  }

  /**
   * Verificador usado na extensão para B-LT e B-LTA: TrustStore só com a raiz de teste e LCR
   * buscada no servidor local pelo {@code OnlineCRLSource}. Sem OCSP e sem busca por AIA.
   */
  CommonCertificateVerifier extensionVerifier() {
    CommonCertificateVerifier verifier = new CommonCertificateVerifier();
    verifier.setTrustedCertSources(trustedRoot());
    verifier.setCrlSource(new OnlineCRLSource(new CommonsDataLoader()));
    verifier.setOcspSource(null);
    verifier.setAIASource(null);
    return verifier;
  }

  /** Para a TSA e a LCR. Depois disso só a validação offline faz sentido. */
  void stopServers() {
    tsaServer.close();
    crlServer.close();
  }

  /**
   * Valida o PDF com o DSS no instante do relógio: TrustStore só com a raiz de teste, a
   * intermediária como certificado auxiliar e a LCR buscada no servidor local.
   */
  Reports validate(byte[] pdf) {
    return onlineValidator(pdf).validateDocument();
  }

  /** Como {@link #validate}, com a {@link #platformPolicy() política da plataforma}. */
  Reports validateWithPlatformPolicy(byte[] pdf) {
    return onlineValidator(pdf).validateDocument(policyStream(platformPolicy()));
  }

  private SignedDocumentValidator onlineValidator(byte[] pdf) {
    CommonCertificateSource adjunct = new CommonCertificateSource();
    adjunct.addCertificate(new CertificateToken(pki.intermediate().certificate()));

    CommonCertificateVerifier verifier = new CommonCertificateVerifier();
    verifier.setTrustedCertSources(trustedRoot());
    verifier.setAdjunctCertSources(adjunct);
    verifier.setCrlSource(new OnlineCRLSource(new CommonsDataLoader()));
    verifier.setOcspSource(null);
    verifier.setAIASource(null);

    SignedDocumentValidator validator =
        SignedDocumentValidator.fromDocument(new InMemoryDocument(pdf));
    validator.setCertificateVerifier(verifier);
    validator.setValidationTime(Date.from(clock.instant()));
    return validator;
  }

  /**
   * Verificador da validação offline: TrustStore só com a raiz de teste e nenhuma fonte online (sem
   * LCR, sem OCSP, sem AIA) nem certificado auxiliar. O DSS usa só o que está no PDF.
   */
  CommonCertificateVerifier offlineVerifier() {
    CommonCertificateVerifier verifier = new CommonCertificateVerifier();
    verifier.setTrustedCertSources(trustedRoot());
    verifier.setCrlSource(null);
    verifier.setOcspSource(null);
    verifier.setAIASource(null);
    return verifier;
  }

  /** Validação offline com a {@link #platformPolicy() política da plataforma}, no instante dado. */
  Reports validateOffline(byte[] pdf, Instant validationTime) {
    return offlineValidator(pdf, validationTime).validateDocument(policyStream(platformPolicy()));
  }

  /** Validação offline com a política padrão do DSS 6.5.1, para os controles. */
  Reports validateOfflineWithDssDefaultPolicy(byte[] pdf, Instant validationTime) {
    return offlineValidator(pdf, validationTime).validateDocument();
  }

  private SignedDocumentValidator offlineValidator(byte[] pdf, Instant validationTime) {
    SignedDocumentValidator validator =
        SignedDocumentValidator.fromDocument(new InMemoryDocument(pdf));
    validator.setCertificateVerifier(offlineVerifier());
    validator.setValidationTime(Date.from(validationTime));
    return validator;
  }

  /**
   * Política de validação da plataforma, em {@code src/test/resources/pades/validation-policy.xml}:
   * cópia do {@code policy/constraint.xml} do {@code dss-policy-jaxb} 6.5.1 com as {@link
   * #FAILING_PDF_CONSTRAINTS restrições de alteração de PDF} em FAIL. O resto é igual ao padrão; o
   * {@code ValidationPolicyTest} confere a diferença.
   */
  static String platformPolicy() {
    return resource(PLATFORM_POLICY);
  }

  /** Política padrão do DSS 6.5.1, lida do classpath. */
  static String defaultPolicy() {
    return resource(DEFAULT_POLICY);
  }

  private static String resource(String name) {
    try (InputStream in = SpikePki.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("Resource not found: " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static InputStream policyStream(String policy) {
    return new ByteArrayInputStream(policy.getBytes(StandardCharsets.UTF_8));
  }

  private CommonTrustedCertificateSource trustedRoot() {
    CommonTrustedCertificateSource trusted = new CommonTrustedCertificateSource();
    trusted.addCertificate(new CertificateToken(pki.root().certificate()));
    return trusted;
  }

  @Override
  public void close() {
    stopServers();
  }
}
