package io.github.okeimind.spikes.s1;

import eu.europa.esig.dss.model.InMemoryDocument;
import eu.europa.esig.dss.model.x509.CertificateToken;
import eu.europa.esig.dss.service.crl.OnlineCRLSource;
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader;
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier;
import eu.europa.esig.dss.spi.x509.CommonCertificateSource;
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource;
import eu.europa.esig.dss.validation.SignedDocumentValidator;
import eu.europa.esig.dss.validation.reports.Reports;
import io.github.okeimind.devtools.CrlPublisher;
import io.github.okeimind.devtools.DevPkiHttpServer;
import io.github.okeimind.devtools.PkiOptions;
import io.github.okeimind.devtools.PkiStore;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.devtools.TestPkiGenerator;
import io.github.okeimind.spikes.s1.signer.DigestSigner;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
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
 * temporário, LCR servida em porta livre do loopback e relógio simulado. O assinante abre o {@code
 * seal.p12} gravado; o TrustStore da validação é só a raiz de teste.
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
  final Path pkiDir;
  private final DevPkiHttpServer crlServer;

  private SpikePki(SimulatedClock clock, TestPki pki, Path pkiDir, DevPkiHttpServer crlServer) {
    this.clock = clock;
    this.pki = pki;
    this.pkiDir = pkiDir;
    this.crlServer = crlServer;
  }

  /** Gera a AC duas horas antes do instante atual, com o relógio parado nesse ponto. */
  static SpikePki start(Path dir) throws IOException {
    SimulatedClock clock =
        new SimulatedClock(
            Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofHours(2)));
    DevPkiHttpServer crlServer = DevPkiHttpServer.bind(0);
    try {
      TestPki pki = TestPkiGenerator.generate(new PkiOptions(clock, crlServer.baseUri()));
      CrlPublisher crls = new CrlPublisher(pki, clock);
      crlServer.startCrls(crls);
      Path pkiDir = dir.resolve("pki");
      PkiStore.write(pki, crls, pkiDir);
      return new SpikePki(clock, pki, pkiDir, crlServer);
    } catch (IOException | RuntimeException e) {
      crlServer.close();
      throw e;
    }
  }

  /** Assinante aberto a partir do {@code seal.p12} gravado. */
  DigestSigner sealSigner() throws IOException {
    char[] password =
        Files.readString(pkiDir.resolve(PkiStore.PASSWORD_FILE), StandardCharsets.UTF_8)
            .strip()
            .toCharArray();
    try (InputStream in = Files.newInputStream(pkiDir.resolve(PkiStore.SEAL_PKCS12))) {
      return DigestSigner.fromPkcs12(in, password, PkiStore.SEAL_ALIAS);
    }
  }

  /**
   * Valida o PDF com o DSS no instante do relógio: TrustStore só com a raiz de teste, a
   * intermediária como certificado auxiliar e a LCR buscada no servidor local.
   */
  Reports validate(byte[] pdf) {
    return validator(pdf).validateDocument();
  }

  /** Como {@link #validate}, com a {@link #platformPolicy() política da plataforma}. */
  Reports validateWithPlatformPolicy(byte[] pdf) {
    return validator(pdf)
        .validateDocument(
            new ByteArrayInputStream(platformPolicy().getBytes(StandardCharsets.UTF_8)));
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

  private SignedDocumentValidator validator(byte[] pdf) {
    CommonTrustedCertificateSource trusted = new CommonTrustedCertificateSource();
    trusted.addCertificate(new CertificateToken(pki.root().certificate()));
    CommonCertificateSource adjunct = new CommonCertificateSource();
    adjunct.addCertificate(new CertificateToken(pki.intermediate().certificate()));

    CommonCertificateVerifier verifier = new CommonCertificateVerifier();
    verifier.setTrustedCertSources(trusted);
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

  @Override
  public void close() {
    crlServer.close();
  }
}
