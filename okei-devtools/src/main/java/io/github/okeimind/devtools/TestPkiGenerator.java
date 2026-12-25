package io.github.okeimind.devtools;

import io.github.okeimind.sealing.protocol.TestCertificateMarker;
import java.math.BigInteger;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.spec.RSAKeyGenParameterSpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERUTF8String;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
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
import org.jspecify.annotations.Nullable;

/**
 * Gera a AC de teste: raiz, intermediária, selo, selo revogado e TSA.
 *
 * <p>Todas as chaves são RSA 3072 e todas as assinaturas são SHA-256 com RSA. O titular de todo
 * certificado tem "TESTE" no nome. As folhas apontam para a LCR da intermediária, e a intermediária
 * aponta para a LCR da raiz. Todo certificado, da raiz às folhas, leva a extensão não crítica de
 * {@link TestCertificateMarker} com a origem {@code okei-devtools}, que o assinante e o papel
 * {@code seal} recusam em produção.
 */
public final class TestPkiGenerator {

  public static final int RSA_KEY_SIZE = 3072;
  public static final String SIGNATURE_ALGORITHM = "SHA256withRSA";
  public static final String SUBJECT_MARKER = "TESTE";

  private static final String ORGANIZATION = "okei-devtools TESTE";

  private final PkiOptions options;
  private final SecureRandom random = new SecureRandom();
  private final JcaX509ExtensionUtils extensionUtils;

  private TestPkiGenerator(PkiOptions options) {
    this.options = options;
    try {
      this.extensionUtils = new JcaX509ExtensionUtils();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("SHA-1 digest unavailable for key identifiers", e);
    }
  }

  /** Gera uma AC de teste nova, com chaves novas. */
  public static TestPki generate(PkiOptions options) {
    return new TestPkiGenerator(options).generate();
  }

  private TestPki generate() {
    Instant notBefore = options.clock().instant().truncatedTo(ChronoUnit.SECONDS);
    Instant caNotAfter = notBefore.plus(options.caValidity());
    Instant leafNotAfter = notBefore.plus(options.leafValidity());

    KeyPair rootKeys = newKeyPair();
    X500Name rootName = name("AC Raiz TESTE");
    X509Certificate root =
        build(
            rootName,
            rootKeys.getPublic(),
            rootName,
            rootKeys.getPublic(),
            rootKeys.getPrivate(),
            notBefore,
            caNotAfter,
            Profile.ROOT,
            null);

    KeyPair intermediateKeys = newKeyPair();
    X500Name intermediateName = name("AC Intermediária TESTE");
    X509Certificate intermediate =
        build(
            intermediateName,
            intermediateKeys.getPublic(),
            rootName,
            rootKeys.getPublic(),
            rootKeys.getPrivate(),
            notBefore,
            caNotAfter,
            Profile.INTERMEDIATE,
            options.rootCrlUri());

    IssuedCertificate seal =
        leaf(
            "Selo TESTE",
            Profile.SEAL,
            intermediateName,
            intermediateKeys,
            notBefore,
            leafNotAfter);
    IssuedCertificate revokedSeal =
        leaf(
            "Selo Revogado TESTE",
            Profile.SEAL,
            intermediateName,
            intermediateKeys,
            notBefore,
            leafNotAfter);
    IssuedCertificate tsa =
        leaf("TSA TESTE", Profile.TSA, intermediateName, intermediateKeys, notBefore, leafNotAfter);

    return new TestPki(
        new IssuedCertificate(root, rootKeys.getPrivate()),
        new IssuedCertificate(intermediate, intermediateKeys.getPrivate()),
        seal,
        revokedSeal,
        tsa,
        options.crlBaseUri());
  }

  private IssuedCertificate leaf(
      String commonName,
      Profile profile,
      X500Name issuerName,
      KeyPair issuerKeys,
      Instant notBefore,
      Instant notAfter) {
    KeyPair keys = newKeyPair();
    X509Certificate certificate =
        build(
            name(commonName),
            keys.getPublic(),
            issuerName,
            issuerKeys.getPublic(),
            issuerKeys.getPrivate(),
            notBefore,
            notAfter,
            profile,
            options.intermediateCrlUri());
    return new IssuedCertificate(certificate, keys.getPrivate());
  }

  private X509Certificate build(
      X500Name subject,
      PublicKey subjectKey,
      X500Name issuer,
      PublicKey issuerKey,
      PrivateKey issuerPrivateKey,
      Instant notBefore,
      Instant notAfter,
      Profile profile,
      @Nullable URI crlUri) {
    try {
      X509v3CertificateBuilder builder =
          new JcaX509v3CertificateBuilder(
              issuer,
              new BigInteger(127, random).add(BigInteger.ONE),
              Date.from(notBefore),
              Date.from(notAfter),
              subject,
              subjectKey);
      builder.addExtension(
          Extension.subjectKeyIdentifier,
          false,
          extensionUtils.createSubjectKeyIdentifier(subjectKey));
      if (profile != Profile.ROOT) {
        builder.addExtension(
            Extension.authorityKeyIdentifier,
            false,
            extensionUtils.createAuthorityKeyIdentifier(issuerKey));
      }
      addProfileExtensions(builder, profile);
      builder.addExtension(
          new ASN1ObjectIdentifier(TestCertificateMarker.OID),
          false,
          new DERUTF8String(TestCertificateMarker.Origin.DEVTOOLS.id()));
      if (crlUri != null) {
        builder.addExtension(Extension.cRLDistributionPoints, false, distributionPoint(crlUri));
      }
      return new JcaX509CertificateConverter()
          .getCertificate(
              builder.build(
                  new JcaContentSignerBuilder(SIGNATURE_ALGORITHM).build(issuerPrivateKey)));
    } catch (CertIOException | OperatorCreationException | GeneralSecurityException e) {
      throw new IllegalStateException("Could not issue test certificate " + subject, e);
    }
  }

  private static void addProfileExtensions(X509v3CertificateBuilder builder, Profile profile)
      throws CertIOException {
    switch (profile) {
      case ROOT -> {
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(1));
        builder.addExtension(
            Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
      }
      case INTERMEDIATE -> {
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(0));
        builder.addExtension(
            Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
      }
      case SEAL -> {
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        builder.addExtension(
            Extension.keyUsage,
            true,
            new KeyUsage(KeyUsage.digitalSignature | KeyUsage.nonRepudiation));
      }
      case TSA -> {
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        builder.addExtension(
            Extension.keyUsage,
            true,
            new KeyUsage(KeyUsage.digitalSignature | KeyUsage.nonRepudiation));
        builder.addExtension(
            Extension.extendedKeyUsage,
            true,
            new ExtendedKeyUsage(KeyPurposeId.id_kp_timeStamping));
      }
    }
  }

  private static CRLDistPoint distributionPoint(URI crlUri) {
    GeneralNames names =
        new GeneralNames(new GeneralName(GeneralName.uniformResourceIdentifier, crlUri.toString()));
    return new CRLDistPoint(
        new DistributionPoint[] {
          new DistributionPoint(new DistributionPointName(names), null, null)
        });
  }

  private static X500Name name(String commonName) {
    return new X500NameBuilder(BCStyle.INSTANCE)
        .addRDN(BCStyle.C, "BR")
        .addRDN(BCStyle.O, ORGANIZATION)
        .addRDN(BCStyle.CN, commonName)
        .build();
  }

  private KeyPair newKeyPair() {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(
          new RSAKeyGenParameterSpec(RSA_KEY_SIZE, RSAKeyGenParameterSpec.F4), random);
      return generator.generateKeyPair();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("RSA key generation unavailable", e);
    }
  }

  private enum Profile {
    ROOT,
    INTERMEDIATE,
    SEAL,
    TSA
  }
}
