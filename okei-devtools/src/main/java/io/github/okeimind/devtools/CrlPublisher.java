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
import org.jspecify.annotations.Nullable;

/**
 * Emite as LCRs da AC de teste: a da raiz, que cobre a intermediária, e a da intermediária, que
 * cobre o selo e a TSA.
 *
 * <p>Cada chamada produz uma LCR nova, com {@code thisUpdate} no instante do relógio. O número da
 * LCR é por emissor: a raiz e a intermediária têm contadores próprios. O número é o instante do
 * relógio em segundos desde a época ou, se esse valor não passar do último número do mesmo emissor,
 * o último mais um. Assim o número cresce dentro do processo e também entre reinícios do {@code
 * serve}, desde que o reinício aconteça depois do segundo do último número emitido.
 *
 * <p>O selo revogado de teste entra na LCR da intermediária desde o início; {@link #revoke}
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
  private @Nullable BigInteger lastRootNumber;
  private @Nullable BigInteger lastIntermediateNumber;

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
    Instant now = clock.instant();
    lastRootNumber = nextNumber(now, lastRootNumber);
    return issue(pki.root(), Map.of(), now, lastRootNumber);
  }

  /** LCR da intermediária, em DER. */
  public synchronized byte[] intermediateCrl() {
    Instant now = clock.instant();
    lastIntermediateNumber = nextNumber(now, lastIntermediateNumber);
    return issue(pki.intermediate(), revokedByIntermediate, now, lastIntermediateNumber);
  }

  private static BigInteger nextNumber(Instant now, @Nullable BigInteger last) {
    BigInteger fromClock = BigInteger.valueOf(now.getEpochSecond());
    return last == null || fromClock.compareTo(last) > 0 ? fromClock : last.add(BigInteger.ONE);
  }

  private byte[] issue(
      IssuedCertificate issuer,
      Map<BigInteger, Instant> revoked,
      Instant now,
      BigInteger crlNumber) {
    Instant thisUpdate = now.truncatedTo(ChronoUnit.SECONDS);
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
