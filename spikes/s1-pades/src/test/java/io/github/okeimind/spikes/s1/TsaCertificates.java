package io.github.okeimind.spikes.s1;

import io.github.okeimind.devtools.CrlPublisher;
import io.github.okeimind.devtools.IssuedCertificate;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.devtools.TestPkiGenerator;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.spec.RSAKeyGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.CRLDistPoint;
import org.bouncycastle.asn1.x509.DistributionPoint;
import org.bouncycastle.asn1.x509.DistributionPointName;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.CertIOException;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * Certificado de TSA com validade própria, emitido pela intermediária de teste. Repete o perfil do
 * {@code okei-devtools} para a TSA: RSA 3072, SHA-256 com RSA, uso estendido {@code timeStamping}
 * crítico, LCR da intermediária e "TESTE" no titular.
 */
final class TsaCertificates {

  private TsaCertificates() {}

  static IssuedCertificate issue(TestPki pki, Instant notBefore, Duration validity) {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(
          new RSAKeyGenParameterSpec(TestPkiGenerator.RSA_KEY_SIZE, RSAKeyGenParameterSpec.F4));
      KeyPair keys = generator.generateKeyPair();
      X509Certificate issuer = pki.intermediate().certificate();
      Instant start = notBefore.truncatedTo(ChronoUnit.SECONDS);
      X509v3CertificateBuilder builder =
          new JcaX509v3CertificateBuilder(
              issuer,
              new BigInteger(127, new SecureRandom()).add(BigInteger.ONE),
              Date.from(start),
              Date.from(start.plus(validity)),
              new X500Name("C=BR,O=okei-devtools TESTE,CN=TSA Longa TESTE"),
              keys.getPublic());
      JcaX509ExtensionUtils utils = new JcaX509ExtensionUtils();
      builder.addExtension(
          Extension.subjectKeyIdentifier,
          false,
          utils.createSubjectKeyIdentifier(keys.getPublic()));
      builder.addExtension(
          Extension.authorityKeyIdentifier, false, utils.createAuthorityKeyIdentifier(issuer));
      builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
      builder.addExtension(
          Extension.keyUsage,
          true,
          new KeyUsage(KeyUsage.digitalSignature | KeyUsage.nonRepudiation));
      builder.addExtension(
          Extension.extendedKeyUsage, true, new ExtendedKeyUsage(KeyPurposeId.id_kp_timeStamping));
      GeneralNames crl =
          new GeneralNames(
              new GeneralName(
                  GeneralName.uniformResourceIdentifier,
                  CrlPublisher.intermediateCrlUri(pki.crlBaseUri()).toString()));
      builder.addExtension(
          Extension.cRLDistributionPoints,
          false,
          new CRLDistPoint(
              new DistributionPoint[] {
                new DistributionPoint(new DistributionPointName(crl), null, null)
              }));
      X509Certificate certificate =
          new JcaX509CertificateConverter()
              .getCertificate(
                  builder.build(
                      new JcaContentSignerBuilder(TestPkiGenerator.SIGNATURE_ALGORITHM)
                          .build(pki.intermediate().privateKey())));
      return new IssuedCertificate(certificate, keys.getPrivate());
    } catch (GeneralSecurityException | CertIOException | OperatorCreationException e) {
      throw new IllegalStateException("Could not issue the test TSA certificate", e);
    }
  }
}
