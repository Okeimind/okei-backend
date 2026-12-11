package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;

import eu.europa.esig.dss.enumerations.CertificateStatus;
import eu.europa.esig.dss.enumerations.Indication;
import eu.europa.esig.dss.enumerations.RevocationReason;
import eu.europa.esig.dss.model.x509.CertificateToken;
import eu.europa.esig.dss.service.crl.OnlineCRLSource;
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader;
import eu.europa.esig.dss.simplecertificatereport.SimpleCertificateReport;
import eu.europa.esig.dss.spi.x509.revocation.crl.CRLToken;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.cert.X509Certificate;
import java.util.Date;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** LCR da AC de teste buscada por HTTP pelas fontes do DSS. */
class DevCrlIT {

  private static LocalPki local;

  @BeforeAll
  static void startServers() throws Exception {
    local = LocalPki.start();
  }

  @AfterAll
  static void stopServers() {
    local.close();
  }

  private static CRLToken fetchCrl(X509Certificate certificate, X509Certificate issuer) {
    return new OnlineCRLSource(new CommonsDataLoader())
        .getRevocationToken(new CertificateToken(certificate), new CertificateToken(issuer));
  }

  private static String id(X509Certificate certificate) {
    return new CertificateToken(certificate).getDSSIdAsString();
  }

  @Test
  void servedCrlReportsTheSealCertificateAsGood() {
    CRLToken token =
        fetchCrl(local.pki.seal().certificate(), local.pki.intermediate().certificate());

    assertThat(token).isNotNull();
    assertThat(token.isValid()).isTrue();
    assertThat(token.getStatus()).isEqualTo(CertificateStatus.GOOD);
    assertThat(token.getSourceURL())
        .isEqualTo(
            local.crlServer.baseUri().resolve(CrlPublisher.INTERMEDIATE_CRL_PATH).toString());
    assertThat(token.getThisUpdate()).isEqualTo(Date.from(local.clock.instant()));
  }

  @Test
  void servedCrlReportsTheRevokedSealCertificateAsRevoked() {
    CRLToken token =
        fetchCrl(local.pki.revokedSeal().certificate(), local.pki.intermediate().certificate());

    assertThat(token).isNotNull();
    assertThat(token.isValid()).isTrue();
    assertThat(token.getStatus()).isEqualTo(CertificateStatus.REVOKED);
    assertThat(token.getReason()).isEqualTo(RevocationReason.KEY_COMPROMISE);
  }

  @Test
  void rootCrlCoversTheIntermediate() {
    CRLToken token =
        fetchCrl(local.pki.intermediate().certificate(), local.pki.root().certificate());

    assertThat(token).isNotNull();
    assertThat(token.isValid()).isTrue();
    assertThat(token.getStatus()).isEqualTo(CertificateStatus.GOOD);
  }

  @Test
  void dssAcceptsTheSealCertificateWithTheServedCrl() {
    SimpleCertificateReport report =
        local.validateWithDss(local.pki.seal().certificate()).getSimpleReport();
    String seal = id(local.pki.seal().certificate());

    assertThat(report.getCertificateIndication(seal)).isEqualTo(Indication.PASSED);
    assertThat(report.getCertificateRevocationDate(seal)).isNull();
  }

  @Test
  void dssRefusesTheRevokedSealCertificate() {
    SimpleCertificateReport report =
        local.validateWithDss(local.pki.revokedSeal().certificate()).getSimpleReport();
    String revoked = id(local.pki.revokedSeal().certificate());

    assertThat(report.getCertificateIndication(revoked)).isNotEqualTo(Indication.PASSED);
    assertThat(report.getCertificateRevocationDate(revoked)).isNotNull();
    assertThat(report.getCertificateRevocationReason(revoked))
        .isEqualTo(RevocationReason.KEY_COMPROMISE);
  }

  @Test
  void crlEndpointServesDerWithTheCrlContentTypeAndRefusesOtherMethods() throws Exception {
    URI uri = local.crlServer.baseUri().resolve(CrlPublisher.INTERMEDIATE_CRL_PATH);
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<byte[]> get =
          client.send(
              HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
      HttpResponse<Void> post =
          client.send(
              HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.noBody()).build(),
              HttpResponse.BodyHandlers.discarding());
      HttpResponse<Void> unknown =
          client.send(
              HttpRequest.newBuilder(local.crlServer.baseUri().resolve("/crl/other.crl"))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.discarding());

      assertThat(get.statusCode()).isEqualTo(200);
      assertThat(get.headers().firstValue("Content-Type")).hasValue(DevPkiHttpServer.PKIX_CRL);
      assertThat(get.body()).isNotEmpty();
      assertThat(post.statusCode()).isEqualTo(405);
      assertThat(unknown.statusCode()).isEqualTo(404);
    }
  }
}
