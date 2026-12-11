package io.github.okeimind.devtools;

import java.math.BigInteger;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.bouncycastle.asn1.x509.CRLNumber;
import org.bouncycastle.asn1.x509.CRLReason;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.X509v2CRLBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CRLConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v2CRLBuilder;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * Emite as LCRs da AC de teste: a da raiz, que cobre a intermediária, e a da intermediária, que
 * cobre o selo e a TSA.
 *
 * <p>Cada chamada produz uma LCR nova, com {@code thisUpdate} no instante do relógio e número
 * crescente. O selo revogado de teste entra na LCR da intermediária desde o início; {@link #revoke}
 * acrescenta outros certificados emitidos pela intermediária.
 */
public final class CrlPublisher {

  public static final String ROOT_CRL_PATH = "/crl/root.crl";
  public static final String INTERMEDIATE_CRL_PATH = "/crl/intermediate.crl";
  public static final Duration DEFAULT_VALIDITY = Duration.ofDays(7);

  private final TestPki pki;
  private final Clock clock;
  private final Duration validity;
  private final Map<BigInteger, Instant> revokedByIntermediate = new LinkedHashMap<>();
  private BigInteger crlNumber = BigInteger.ZERO;

  public CrlPublisher(TestPki pki, Clock clock, Duration validity) {
    this.pki = Objects.requireNonNull(pki, "pki");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.validity = Objects.requireNonNull(validity, "validity");
    if (validity.isNegative() || validity.isZero()) {
      throw new IllegalArgumentException("validity must be positive");
    }
    X509Certificate revoked = pki.revokedSeal().certificate();
    revokedByIntermediate.put(revoked.getSerialNumber(), revoked.getNotBefore().toInstant());
  }

  public CrlPublisher(TestPki pki, Clock clock) {
    this(pki, clock, DEFAULT_VALIDITY);
  }

  public static URI rootCrlUri(URI baseUri) {
    return baseUri.resolve(ROOT_CRL_PATH);
  }

  public static URI intermediateCrlUri(URI baseUri) {
    return baseUri.resolve(INTERMEDIATE_CRL_PATH);
  }

  /** Revoga um certificado emitido pela intermediária a partir do instante dado. */
  public synchronized void revoke(X509Certificate certificate, Instant revokedAt) {
    if (!certificate
        .getIssuerX500Principal()
        .equals(pki.intermediate().certificate().getSubjectX500Principal())) {
      throw new IllegalArgumentException("certificate was not issued by the test intermediate CA");
    }
    revokedByIntermediate.put(
        certificate.getSerialNumber(), revokedAt.truncatedTo(ChronoUnit.SECONDS));
  }

  /** LCR da raiz, em DER. Não lista nenhum certificado revogado. */
  public synchronized byte[] rootCrl() {
    return issue(pki.root(), Map.of());
  }

  /** LCR da intermediária, em DER. */
  public synchronized byte[] intermediateCrl() {
    return issue(pki.intermediate(), revokedByIntermediate);
  }

  private byte[] issue(IssuedCertificate issuer, Map<BigInteger, Instant> revoked) {
    Instant thisUpdate = clock.instant().truncatedTo(ChronoUnit.SECONDS);
    crlNumber = crlNumber.add(BigInteger.ONE);
    try {
      X509v2CRLBuilder builder =
          new JcaX509v2CRLBuilder(issuer.certificate(), Date.from(thisUpdate));
      builder.setNextUpdate(Date.from(thisUpdate.plus(validity)));
      builder.addExtension(
          Extension.authorityKeyIdentifier,
          false,
          new JcaX509ExtensionUtils().createAuthorityKeyIdentifier(issuer.certificate()));
      builder.addExtension(Extension.cRLNumber, false, new CRLNumber(crlNumber));
      revoked.forEach((serial, revokedAt) ->
          builder.addCRLEntry(serial, Date.from(revokedAt), CRLReason.keyCompromise));
      return new JcaX509CRLConverter()
          .getCRL(
              builder.build(
                  new JcaContentSignerBuilder(TestPkiGenerator.SIGNATURE_ALGORITHM)
                      .build(issuer.privateKey())))
          .getEncoded();
    } catch (java.io.IOException | OperatorCreationException | GeneralSecurityException e) {
      throw new IllegalStateException("Could not issue test CRL", e);
    }
  }
}
