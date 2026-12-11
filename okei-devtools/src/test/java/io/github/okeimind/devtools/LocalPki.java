package io.github.okeimind.devtools;

import eu.europa.esig.dss.model.x509.CertificateToken;
import eu.europa.esig.dss.service.crl.OnlineCRLSource;
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader;
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier;
import eu.europa.esig.dss.spi.x509.CommonCertificateSource;
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource;
import eu.europa.esig.dss.validation.CertificateValidator;
import eu.europa.esig.dss.validation.reports.CertificateReports;
import java.io.IOException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * AC de teste com a LCR e a TSA servidas por HTTP em portas livres do loopback, para os testes de
 * integração. O relógio é fixo no instante da criação.
 */
final class LocalPki implements AutoCloseable {

  final Clock clock;
  final TestPki pki;
  final CrlPublisher crls;
  final DevPkiHttpServer crlServer;
  final DevPkiHttpServer tsaServer;

  private LocalPki(
      Clock clock,
      TestPki pki,
      CrlPublisher crls,
      DevPkiHttpServer crlServer,
      DevPkiHttpServer tsaServer) {
    this.clock = clock;
    this.pki = pki;
    this.crls = crls;
    this.crlServer = crlServer;
    this.tsaServer = tsaServer;
  }

  static LocalPki start() throws IOException {
    Clock clock = Clock.fixed(Instant.now().truncatedTo(ChronoUnit.SECONDS), ZoneOffset.UTC);
    DevPkiHttpServer crlServer = DevPkiHttpServer.bind(0);
    try {
      TestPki pki = TestPkiGenerator.generate(new PkiOptions(clock, crlServer.baseUri()));
      CrlPublisher crls = new CrlPublisher(pki, clock);
      crlServer.startCrls(crls);
      DevPkiHttpServer tsaServer =
          DevPkiHttpServer.startTsa(0, new DevTsa(pki.tsa(), pki.chainOf(pki.tsa()), clock));
      return new LocalPki(clock, pki, crls, crlServer, tsaServer);
    } catch (IOException | RuntimeException e) {
      crlServer.close();
      throw e;
    }
  }

  /**
   * Valida um certificado com o DSS: TrustStore só com a raiz de teste, a intermediária como
   * certificado auxiliar e a LCR buscada por HTTP no servidor local.
   */
  CertificateReports validateWithDss(X509Certificate certificate) {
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

    CertificateValidator validator =
        CertificateValidator.fromCertificate(new CertificateToken(certificate));
    validator.setCertificateVerifier(verifier);
    return validator.validate();
  }

  @Override
  public void close() {
    tsaServer.close();
    crlServer.close();
  }
}
