package io.github.okeimind.spikes.s2.verify;

import eu.europa.esig.dss.enumerations.Indication;
import eu.europa.esig.dss.enumerations.TimestampType;
import eu.europa.esig.dss.model.InMemoryDocument;
import eu.europa.esig.dss.model.x509.CertificateToken;
import eu.europa.esig.dss.service.crl.OnlineCRLSource;
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader;
import eu.europa.esig.dss.simplereport.SimpleReport;
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier;
import eu.europa.esig.dss.spi.x509.CommonCertificateSource;
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource;
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken;
import eu.europa.esig.dss.validation.timestamp.DetachedTimestampValidator;
import io.github.okeimind.spikes.s2.anchor.TimestampTokens;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Objects;

/**
 * Validação do carimbo do checkpoint pelo DSS: o message imprint precisa ser o SHA-256 dos dados
 * carimbados (o {@code checkpoint_hash}; na parte 1, a raiz), e o carimbo precisa ser validado como
 * {@code PASSED} pela política padrão do DSS para carimbos, com o TrustStore dado, os certificados
 * auxiliares e a LCR buscada por HTTP. O instante de validação vem do relógio injetado.
 */
public final class DssRootTimestampValidator implements RootTimestampValidator {

  private final List<X509Certificate> trusted;
  private final List<X509Certificate> adjunct;
  private final Clock clock;

  public DssRootTimestampValidator(
      List<X509Certificate> trusted, List<X509Certificate> adjunct, Clock clock) {
    this.trusted = List.copyOf(trusted);
    this.adjunct = List.copyOf(adjunct);
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public TimestampCheck check(byte[] tokenBytes, byte[] stampedData) {
    TimestampToken token;
    try {
      token = TimestampTokens.parse(tokenBytes);
    } catch (IllegalArgumentException e) {
      return new TimestampCheck(false, null, "unreadable token");
    }
    Instant genTime = token.getGenerationTime().toInstant();
    if (!token.matchData(new InMemoryDocument(stampedData))) {
      return new TimestampCheck(false, genTime, "message imprint does not match the stamped data");
    }

    DetachedTimestampValidator validator =
        new DetachedTimestampValidator(
            new InMemoryDocument(tokenBytes), TimestampType.CONTENT_TIMESTAMP);
    validator.setTimestampedData(new InMemoryDocument(stampedData));
    validator.setCertificateVerifier(verifier());
    validator.setValidationTime(Date.from(clock.instant()));
    SimpleReport report = validator.validateDocument().getSimpleReport();
    List<String> ids = report.getTimestampIdList();
    if (ids.size() != 1) {
      return new TimestampCheck(false, genTime, "expected one timestamp, found " + ids.size());
    }
    Indication indication = report.getIndication(ids.getFirst());
    if (indication != Indication.PASSED) {
      return new TimestampCheck(
          false, genTime, indication + "/" + report.getSubIndication(ids.getFirst()));
    }
    return new TimestampCheck(true, genTime, "ok");
  }

  private CommonCertificateVerifier verifier() {
    CommonTrustedCertificateSource trustedSource = new CommonTrustedCertificateSource();
    trusted.forEach(c -> trustedSource.addCertificate(new CertificateToken(c)));
    CommonCertificateSource adjunctSource = new CommonCertificateSource();
    adjunct.forEach(c -> adjunctSource.addCertificate(new CertificateToken(c)));

    CommonCertificateVerifier verifier = new CommonCertificateVerifier();
    verifier.setTrustedCertSources(trustedSource);
    verifier.setAdjunctCertSources(adjunctSource);
    verifier.setCrlSource(new OnlineCRLSource(new CommonsDataLoader()));
    verifier.setOcspSource(null);
    verifier.setAIASource(null);
    return verifier;
  }
}
