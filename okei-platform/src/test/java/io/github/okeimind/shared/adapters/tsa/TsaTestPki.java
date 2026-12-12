package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.devtools.IssuedCertificate;
import io.github.okeimind.devtools.PkiOptions;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.devtools.TestPkiGenerator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * AC de teste dos testes da TSA, gerada uma vez por JVM: a AC do ambiente {@code production}, a do
 * {@code sandbox}, uma AC de fora e certificados de TSA defeituosos emitidos pela intermediária da
 * AC de {@code production}. Tudo em memória; as âncoras vão para PEM num diretório temporário, só
 * com certificados públicos.
 */
final class TsaTestPki {

  /** Instante inicial do relógio simulado dos testes; os certificados valem a partir dele. */
  static final Instant START = Instant.parse("2026-03-02T12:00:00Z");

  private static final URI CRL = URI.create("http://localhost:9");
  private static final SecureRandom RANDOM = new SecureRandom();

  private static volatile TsaTestPki instance;

  final TestPki production;
  final TestPki sandbox;
  final TestPki other;

  /** TSA da AC de production com o uso estendido timeStamping não crítico. */
  final IssuedCertificate nonCriticalEkuTsa;

  /** TSA da AC de production vencida um dia antes de {@link #START}. */
  final IssuedCertificate expiredTsa;

  private final Path directory;

  private TsaTestPki() {
    Clock clock = Clock.fixed(START, ZoneOffset.UTC);
    production = TestPkiGenerator.generate(new PkiOptions(clock, CRL));
    sandbox = TestPkiGenerator.generate(new PkiOptions(clock, CRL));
    other = TestPkiGenerator.generate(new PkiOptions(clock, CRL));
    nonCriticalEkuTsa =
        issue(
            production, "TSA EKU nao critico TESTE", START, START.plusSeconds(86_400 * 30), false);
    expiredTsa =
        issue(
            production,
            "TSA vencida TESTE",
            START.minusSeconds(86_400 * 3),
            START.minusSeconds(86_400),
            true);
    try {
      directory = Files.createTempDirectory("okei-tsa-anchors");
      directory.toFile().deleteOnExit();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static TsaTestPki get() {
    TsaTestPki current = instance;
    if (current == null) {
      synchronized (TsaTestPki.class) {
        current = instance;
        if (current == null) {
          current = new TsaTestPki();
          instance = current;
        }
      }
    }
    return current;
  }

  /** Assinante de carimbo com a TSA e a cadeia da AC. */
  static TokenMinter.Signer tsaOf(TestPki pki) {
    return new TokenMinter.Signer(pki.tsa(), pki.chainOf(pki.tsa()));
  }

  /** Assinante com outro certificado da AC, emitido pela intermediária. */
  static TokenMinter.Signer signerOf(TestPki pki, IssuedCertificate leaf) {
    return new TokenMinter.Signer(leaf, pki.chainOf(leaf));
  }

  /** Endereço {@code file:} de um PEM com a raiz da AC, para {@code trust-anchors}. */
  String anchorOf(TestPki pki) {
    return pem(pki.root().certificate());
  }

  String pem(X509Certificate certificate) {
    try {
      Path file = Files.createTempFile(directory, "anchor", ".pem");
      file.toFile().deleteOnExit();
      String body =
          Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
              .encodeToString(certificate.getEncoded());
      Files.writeString(
          file, "-----BEGIN CERTIFICATE-----\n" + body + "\n-----END CERTIFICATE-----\n");
      return "file:" + file.toAbsolutePath();
    } catch (IOException | GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static IssuedCertificate issue(
      TestPki pki, String commonName, Instant notBefore, Instant notAfter, boolean ekuCritical) {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048, RANDOM);
      KeyPair keys = generator.generateKeyPair();
      X509Certificate issuer = pki.intermediate().certificate();
      JcaX509ExtensionUtils extensions = new JcaX509ExtensionUtils();
      JcaX509v3CertificateBuilder builder =
          new JcaX509v3CertificateBuilder(
              X500Name.getInstance(issuer.getSubjectX500Principal().getEncoded()),
              new BigInteger(127, RANDOM).add(BigInteger.ONE),
              Date.from(notBefore),
              Date.from(notAfter),
              new X500Name("C=BR, O=okei-devtools TESTE, CN=" + commonName),
              keys.getPublic());
      builder.addExtension(
          Extension.subjectKeyIdentifier,
          false,
          extensions.createSubjectKeyIdentifier(keys.getPublic()));
      builder.addExtension(
          Extension.authorityKeyIdentifier,
          false,
          extensions.createAuthorityKeyIdentifier(issuer.getPublicKey()));
      builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
      builder.addExtension(
          Extension.keyUsage,
          true,
          new KeyUsage(KeyUsage.digitalSignature | KeyUsage.nonRepudiation));
      builder.addExtension(
          Extension.extendedKeyUsage,
          ekuCritical,
          new ExtendedKeyUsage(KeyPurposeId.id_kp_timeStamping));
      X509Certificate certificate =
          new JcaX509CertificateConverter()
              .getCertificate(
                  builder.build(
                      new JcaContentSignerBuilder("SHA256withRSA")
                          .build(pki.intermediate().privateKey())));
      return new IssuedCertificate(certificate, keys.getPrivate());
    } catch (Exception e) {
      throw new IllegalStateException("could not issue " + commonName, e);
    }
  }

  static List<X509Certificate> chain(TestPki pki, IssuedCertificate leaf) {
    return pki.chainOf(leaf);
  }
}
