package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.net.URI;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.time.Duration;
import java.time.Instant;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** LCRs emitidas pela raiz e pela intermediária de teste. */
class CrlPublisherTest {

  private static final Instant NOW = Instant.parse("2026-12-11T13:15:30Z");

  private static TestPki pki;
  private MutableClock clock;
  private CrlPublisher crls;

  @BeforeAll
  static void generate() {
    pki =
        TestPkiGenerator.generate(
            new PkiOptions(new MutableClock(NOW), URI.create("http://localhost:18319")));
  }

  @BeforeEach
  void newPublisher() {
    clock = new MutableClock(NOW);
    crls = new CrlPublisher(pki, clock);
  }

  private static X509CRL parse(byte[] der) throws Exception {
    return (X509CRL)
        CertificateFactory.getInstance("X.509").generateCRL(new ByteArrayInputStream(der));
  }

  private static BigInteger crlNumber(X509CRL crl) throws Exception {
    return ASN1Integer.getInstance(
            JcaX509ExtensionUtils.parseExtensionValue(
                crl.getExtensionValue(Extension.cRLNumber.getId())))
        .getValue();
  }

  @Test
  void intermediateCrlIsSignedByTheIntermediateAndListsOnlyTheRevokedSeal() throws Exception {
    X509CRL crl = parse(crls.intermediateCrl());

    crl.verify(pki.intermediate().certificate().getPublicKey());
    assertThat(crl.getIssuerX500Principal())
        .isEqualTo(pki.intermediate().certificate().getSubjectX500Principal());
    assertThat(crl.getSigAlgOID()).isEqualTo("1.2.840.113549.1.1.11");
    assertThat(crl.isRevoked(pki.revokedSeal().certificate())).isTrue();
    assertThat(crl.isRevoked(pki.seal().certificate())).isFalse();
    assertThat(crl.isRevoked(pki.tsa().certificate())).isFalse();
    assertThat(crl.getRevokedCertificates()).hasSize(1);
  }

  @Test
  void rootCrlIsSignedByTheRootAndListsNothing() throws Exception {
    X509CRL crl = parse(crls.rootCrl());

    crl.verify(pki.root().certificate().getPublicKey());
    assertThat(crl.isRevoked(pki.intermediate().certificate())).isFalse();
    assertThat(crl.getRevokedCertificates()).isNull();
  }

  @Test
  void updateTimesComeFromTheClock() throws Exception {
    X509CRL first = parse(crls.intermediateCrl());
    clock.advance(Duration.ofHours(2));
    X509CRL second = parse(crls.intermediateCrl());

    assertThat(first.getThisUpdate().toInstant()).isEqualTo(NOW);
    assertThat(first.getNextUpdate().toInstant())
        .isEqualTo(NOW.plus(CrlPublisher.DEFAULT_VALIDITY));
    assertThat(second.getThisUpdate().toInstant()).isEqualTo(NOW.plus(Duration.ofHours(2)));
  }

  @Test
  void crlNumberIsTheClockInSecondsSinceTheEpoch() throws Exception {
    assertThat(crlNumber(parse(crls.rootCrl()))).isEqualTo(NOW.getEpochSecond());
    assertThat(crlNumber(parse(crls.intermediateCrl()))).isEqualTo(NOW.getEpochSecond());

    clock.advance(Duration.ofMinutes(3));

    assertThat(crlNumber(parse(crls.intermediateCrl())))
        .isEqualTo(NOW.plus(Duration.ofMinutes(3)).getEpochSecond());
  }

  @Test
  void crlNumbersOfTheSameIssuerInTheSameSecondGrow() throws Exception {
    BigInteger first = crlNumber(parse(crls.intermediateCrl()));
    BigInteger second = crlNumber(parse(crls.intermediateCrl()));
    BigInteger third = crlNumber(parse(crls.intermediateCrl()));
    BigInteger firstRoot = crlNumber(parse(crls.rootCrl()));
    BigInteger secondRoot = crlNumber(parse(crls.rootCrl()));

    assertThat(second).isGreaterThan(first);
    assertThat(third).isGreaterThan(second);
    assertThat(secondRoot).isGreaterThan(firstRoot);
  }

  @Test
  void eachIssuerHasItsOwnCounter() throws Exception {
    for (int i = 0; i < 5; i++) {
      crls.intermediateCrl();
    }
    CrlPublisher rootsFirst = new CrlPublisher(pki, clock);
    for (int i = 0; i < 5; i++) {
      rootsFirst.rootCrl();
    }

    BigInteger rootAfterIntermediates = crlNumber(parse(crls.rootCrl()));
    BigInteger intermediateAfterRoots = crlNumber(parse(rootsFirst.intermediateCrl()));
    BigInteger rootAlone = crlNumber(parse(new CrlPublisher(pki, clock).rootCrl()));
    BigInteger intermediateAlone = crlNumber(parse(new CrlPublisher(pki, clock).intermediateCrl()));

    assertThat(rootAfterIntermediates).isEqualTo(rootAlone).isEqualTo(NOW.getEpochSecond());
    assertThat(intermediateAfterRoots).isEqualTo(intermediateAlone).isEqualTo(NOW.getEpochSecond());
  }

  @Test
  void restartedPublisherIssuesHigherNumbersForEachIssuer() throws Exception {
    BigInteger lastRoot = BigInteger.ZERO;
    BigInteger lastIntermediate = BigInteger.ZERO;
    for (int i = 0; i < 3; i++) {
      lastRoot = crlNumber(parse(crls.rootCrl()));
      lastIntermediate = crlNumber(parse(crls.intermediateCrl()));
    }

    clock.advance(Duration.ofSeconds(5));
    CrlPublisher restarted = new CrlPublisher(pki, clock);

    assertThat(crlNumber(parse(restarted.intermediateCrl()))).isGreaterThan(lastIntermediate);
    assertThat(crlNumber(parse(restarted.rootCrl()))).isGreaterThan(lastRoot);
  }

  @Test
  void revokeAddsTheCertificateToTheNextIntermediateCrl() throws Exception {
    Instant revokedAt = NOW.plus(Duration.ofMinutes(5));
    crls.revoke(pki.tsa().certificate(), revokedAt);

    X509CRL crl = parse(crls.intermediateCrl());

    assertThat(crl.isRevoked(pki.tsa().certificate())).isTrue();
    assertThat(crl.getRevokedCertificate(pki.tsa().certificate()).getRevocationDate().toInstant())
        .isEqualTo(revokedAt);
    assertThat(crl.isRevoked(pki.seal().certificate())).isFalse();
  }

  @Test
  void revokeRefusesACertificateNotIssuedByTheIntermediate() {
    assertThatThrownBy(() -> crls.revoke(pki.intermediate().certificate(), NOW))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
