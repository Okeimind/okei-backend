package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.security.cert.CertPath;
import java.security.cert.CertPathValidator;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x500.style.IETFUtils;
import org.bouncycastle.asn1.x509.CRLDistPoint;
import org.bouncycastle.asn1.x509.DistributionPoint;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Perfil dos certificados da AC de teste. */
class TestPkiGeneratorTest {

  private static final String SHA256_WITH_RSA_OID = "1.2.840.113549.1.1.11";
  private static final String TIME_STAMPING_OID = "1.3.6.1.5.5.7.3.8";
  private static final Instant NOW = Instant.parse("2026-12-11T13:15:30Z");
  private static final URI CRL_BASE = URI.create("http://localhost:18319");

  private static TestPki pki;

  @BeforeAll
  static void generate() {
    pki = TestPkiGenerator.generate(new PkiOptions(Clock.fixed(NOW, ZoneOffset.UTC), CRL_BASE));
  }

  static Stream<X509Certificate> allCertificates() {
    return pki.allCertificates().stream();
  }

  static Stream<IssuedCertificate> allIssued() {
    return Stream.of(pki.root(), pki.intermediate(), pki.seal(), pki.revokedSeal(), pki.tsa());
  }

  static Stream<IssuedCertificate> leaves() {
    return Stream.of(pki.seal(), pki.revokedSeal(), pki.tsa());
  }

  private static String subjectAttribute(X509Certificate certificate, ASN1ObjectIdentifier type) {
    X500Name name = X500Name.getInstance(certificate.getSubjectX500Principal().getEncoded());
    return IETFUtils.valueToString(name.getRDNs(type)[0].getFirst().getValue());
  }

  static List<String> crlUrls(X509Certificate certificate) throws Exception {
    byte[] value = certificate.getExtensionValue(Extension.cRLDistributionPoints.getId());
    if (value == null) {
      return List.of();
    }
    ASN1Primitive parsed = JcaX509ExtensionUtils.parseExtensionValue(value);
    return Arrays.stream(CRLDistPoint.getInstance(parsed).getDistributionPoints())
        .map(DistributionPoint::getDistributionPoint)
        .flatMap(name -> Arrays.stream(GeneralNames.getInstance(name.getName()).getNames()))
        .filter(name -> name.getTagNo() == GeneralName.uniformResourceIdentifier)
        .map(name -> name.getName().toString())
        .toList();
  }

  @ParameterizedTest
  @MethodSource("allCertificates")
  void everySubjectNameCarriesTheTestMarker(X509Certificate certificate) {
    assertThat(subjectAttribute(certificate, BCStyle.CN)).contains(TestPkiGenerator.SUBJECT_MARKER);
    assertThat(subjectAttribute(certificate, BCStyle.O)).contains(TestPkiGenerator.SUBJECT_MARKER);
  }

  /** OID e valor por literal: UTF8String "okei-devtools" dentro do OCTET STRING da extensão. */
  @ParameterizedTest
  @MethodSource("allCertificates")
  void everyCertificateCarriesTheNonCriticalTestMarker(X509Certificate certificate) {
    String oid = "2.25.129685407192893312866876761888538411758";

    assertThat(certificate.getExtensionValue(oid))
        .isEqualTo(HexFormat.of().parseHex("040f0c0d6f6b65692d646576746f6f6c73"));
    assertThat(certificate.getNonCriticalExtensionOIDs()).contains(oid);
    assertThat(certificate.getCriticalExtensionOIDs()).doesNotContain(oid);
  }

  @ParameterizedTest
  @MethodSource("allIssued")
  void everyKeyIsRsa3072AndEverySignatureIsSha256WithRsa(IssuedCertificate issued) {
    X509Certificate certificate = issued.certificate();

    assertThat(((RSAPublicKey) certificate.getPublicKey()).getModulus().bitLength())
        .isEqualTo(3072);
    assertThat(((RSAPrivateCrtKey) issued.privateKey()).getModulus())
        .isEqualTo(((RSAPublicKey) certificate.getPublicKey()).getModulus());
    assertThat(certificate.getSigAlgOID()).isEqualTo(SHA256_WITH_RSA_OID);
  }

  @Test
  void tsaCertificateHasCriticalTimeStampingExtendedKeyUsageOnly() throws Exception {
    X509Certificate tsa = pki.tsa().certificate();

    assertThat(tsa.getExtendedKeyUsage()).containsExactly(TIME_STAMPING_OID);
    assertThat(tsa.getCriticalExtensionOIDs()).contains(Extension.extendedKeyUsage.getId());
    assertThat(tsa.getKeyUsage()[0]).as("digitalSignature").isTrue();
    assertThat(tsa.getBasicConstraints()).isEqualTo(-1);
  }

  @Test
  void sealCertificatesHaveDigitalSignatureKeyUsage() throws Exception {
    for (IssuedCertificate seal : List.of(pki.seal(), pki.revokedSeal())) {
      X509Certificate certificate = seal.certificate();
      boolean[] keyUsage = certificate.getKeyUsage();

      assertThat(keyUsage[0]).as("digitalSignature").isTrue();
      assertThat(keyUsage[1]).as("nonRepudiation").isTrue();
      assertThat(keyUsage[5]).as("keyCertSign").isFalse();
      assertThat(certificate.getCriticalExtensionOIDs()).contains(Extension.keyUsage.getId());
      assertThat(certificate.getBasicConstraints()).isEqualTo(-1);
      assertThat(certificate.getExtendedKeyUsage()).isNull();
    }
  }

  @Test
  void caCertificatesCanSignCertificatesAndCrls() {
    X509Certificate root = pki.root().certificate();
    X509Certificate intermediate = pki.intermediate().certificate();

    assertThat(root.getBasicConstraints()).isEqualTo(1);
    assertThat(intermediate.getBasicConstraints()).isZero();
    for (X509Certificate ca : List.of(root, intermediate)) {
      assertThat(ca.getKeyUsage()[5]).as("keyCertSign").isTrue();
      assertThat(ca.getKeyUsage()[6]).as("cRLSign").isTrue();
    }
    assertThat(root.getSubjectX500Principal()).isEqualTo(root.getIssuerX500Principal());
  }

  @ParameterizedTest
  @MethodSource("leaves")
  void leafChainValidatesUpToTheTestRoot(IssuedCertificate leaf) throws Exception {
    CertificateFactory factory = CertificateFactory.getInstance("X.509");
    CertPath path =
        factory.generateCertPath(List.of(leaf.certificate(), pki.intermediate().certificate()));
    PKIXParameters parameters =
        new PKIXParameters(Set.of(new TrustAnchor(pki.root().certificate(), null)));
    parameters.setRevocationEnabled(false);
    parameters.setDate(Date.from(NOW));

    CertPathValidator.getInstance("PKIX").validate(path, parameters);
  }

  @Test
  void chainDoesNotValidateAgainstAnotherRoot() throws Exception {
    TestPki other =
        TestPkiGenerator.generate(new PkiOptions(Clock.fixed(NOW, ZoneOffset.UTC), CRL_BASE));
    CertPath path =
        CertificateFactory.getInstance("X.509")
            .generateCertPath(List.of(pki.seal().certificate(), pki.intermediate().certificate()));
    PKIXParameters parameters =
        new PKIXParameters(Set.of(new TrustAnchor(other.root().certificate(), null)));
    parameters.setRevocationEnabled(false);
    parameters.setDate(Date.from(NOW));

    assertThatThrownBy(() -> CertPathValidator.getInstance("PKIX").validate(path, parameters))
        .isInstanceOf(CertPathValidatorException.class);
  }

  @Test
  void leavesPointToTheIntermediateCrlAndTheIntermediateToTheRootCrl() throws Exception {
    assertThat(crlUrls(pki.root().certificate())).isEmpty();
    assertThat(crlUrls(pki.intermediate().certificate()))
        .containsExactly("http://localhost:18319/crl/root.crl");
    for (IssuedCertificate leaf : leaves().toList()) {
      assertThat(crlUrls(leaf.certificate()))
          .containsExactly("http://localhost:18319/crl/intermediate.crl");
    }
  }

  @Test
  void validityStartsAtTheInjectedClock() {
    for (X509Certificate certificate : pki.allCertificates()) {
      assertThat(certificate.getNotBefore().toInstant()).isEqualTo(NOW);
    }
    assertThat(pki.root().certificate().getNotAfter().toInstant())
        .isEqualTo(NOW.plus(PkiOptions.DEFAULT_CA_VALIDITY));
    assertThat(pki.seal().certificate().getNotAfter().toInstant())
        .isEqualTo(NOW.plus(PkiOptions.DEFAULT_LEAF_VALIDITY));
  }

  @Test
  void shortLeafValiditySimulatesAnExpiredCertificate() throws Exception {
    MutableClock clock = new MutableClock(NOW);
    TestPki shortLived =
        TestPkiGenerator.generate(
            new PkiOptions(clock, CRL_BASE, Duration.ofDays(30), Duration.ofDays(1)));
    X509Certificate seal = shortLived.seal().certificate();

    seal.checkValidity(Date.from(NOW.plus(Duration.ofHours(23))));
    assertThatThrownBy(() -> seal.checkValidity(Date.from(NOW.plus(Duration.ofDays(2)))))
        .isInstanceOf(CertificateExpiredException.class);
  }

  @Test
  void serialNumbersArePositiveAndDistinct() {
    assertThat(pki.allCertificates())
        .extracting(X509Certificate::getSerialNumber)
        .doesNotHaveDuplicates()
        .allSatisfy(serial -> assertThat(serial.signum()).isPositive());
  }

  @Test
  void optionsRefuseAnInvalidCrlAddressOrValidity() {
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    assertThatThrownBy(() -> new PkiOptions(clock, URI.create("https://localhost:1")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new PkiOptions(clock, CRL_BASE, Duration.ZERO, Duration.ofDays(1)))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
