package io.github.okeimind.devtools;

import io.github.okeimind.devtools.SealCertificateCase.Requirement;
import io.github.okeimind.sealing.protocol.TestCertificateMarker;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.spec.AlgorithmParameterSpec;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERUTF8String;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.CertIOException;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * A tabela de certificados de selo aceitos e recusados, uma só para os dois lados que a conferem: o
 * {@code seal-signer}, na subida e na montagem do pacote, e o papel {@code seal}. O teste de cada
 * lado percorre {@link #at} e compara com o {@link SealCertificateCase#acceptedInProduction} ou o
 * {@link SealCertificateCase#acceptedOutsideProduction} do caso.
 *
 * <p>Os requisitos seguem o perfil de selo eletrônico do DOC-ICP-04 versão 8.3, Anexo I, item 2:
 * {@code digitalSignature} é obrigatório, e {@code keyEncipherment} e {@code nonRepudiation} são só
 * permitidos.
 *
 * <p>As chaves são geradas a cada chamada. Todo certificado leva a marca de AC de teste, com a
 * origem {@code okei-devtools}.
 */
public final class SealCertificateCases {

  private static final String SHA256 = "SHA256withRSA";
  private static final String SHA256_EC = "SHA256withECDSA";
  private static final String SHA1 = "SHA1withRSA";
  private static final int CA_USAGE = KeyUsage.keyCertSign | KeyUsage.cRLSign;
  private static final Duration YEAR = Duration.ofDays(365);
  private static final Duration DAY = Duration.ofDays(1);

  private final SecureRandom random = new SecureRandom();
  private final Instant now;

  private SealCertificateCases(Instant now) {
    this.now = now;
  }

  /** Os casos, com as validades em volta do instante dado. */
  public static List<SealCertificateCase> at(Instant now) {
    return new SealCertificateCases(now).cases();
  }

  /** Um certificado da cadeia. {@code usage} nulo emite sem {@code keyUsage}. */
  private record Profile(
      KeyPair keys,
      String signature,
      boolean authority,
      Integer usage,
      Instant notBefore,
      Instant notAfter) {

    Profile withKeys(KeyPair other) {
      return new Profile(other, signature, authority, usage, notBefore, notAfter);
    }

    Profile signedWith(String other) {
      return new Profile(keys, other, authority, usage, notBefore, notAfter);
    }

    Profile asAuthority() {
      return new Profile(keys, signature, true, usage | CA_USAGE, notBefore, notAfter);
    }

    Profile withUsage(Integer other) {
      return new Profile(keys, signature, authority, other, notBefore, notAfter);
    }

    Profile valid(Instant from, Instant until) {
      return new Profile(keys, signature, authority, usage, from, until);
    }
  }

  private List<SealCertificateCase> cases() {
    Profile root = new Profile(rsa(2048), SHA256, true, CA_USAGE, now.minus(YEAR), now.plus(YEAR));
    Profile ca = root.withKeys(rsa(2048));
    Profile seal =
        new Profile(
            rsa(2048), SHA256, false, KeyUsage.digitalSignature, now.minus(YEAR), now.plus(YEAR));
    Instant yesterday = now.minus(DAY);
    Instant tomorrow = now.plus(DAY);

    List<SealCertificateCase> cases = new ArrayList<>();
    cases.add(accepted("RSA 2048, SHA-256 e só digitalSignature", root, ca, seal));
    cases.add(
        accepted(
            "perfil completo da ICP-Brasil",
            root,
            ca,
            seal.withUsage(
                KeyUsage.digitalSignature | KeyUsage.keyEncipherment | KeyUsage.nonRepudiation)));
    cases.add(accepted("autoassinatura da âncora com SHA-1", root.signedWith(SHA1), ca, seal));
    cases.add(
        accepted(
            "intermediária com chave EC", root, ca.withKeys(ec()), seal.signedWith(SHA256_EC)));

    cases.add(refused("RSA de 1024 bits", Requirement.KEY, root, ca, seal.withKeys(rsa(1024))));
    cases.add(refused("chave EC", Requirement.KEY, root, ca, seal.withKeys(ec())));
    cases.add(
        refused(
            "intermediária com RSA de 1024 bits",
            Requirement.KEY,
            root,
            ca.withKeys(rsa(1024)),
            seal));
    cases.add(
        refused("selo assinado com SHA-1", Requirement.SIGNATURE, root, ca, seal.signedWith(SHA1)));
    cases.add(
        refused(
            "intermediária assinada com SHA-1",
            Requirement.SIGNATURE,
            root,
            ca.signedWith(SHA1),
            seal));
    cases.add(refused("AC como selo", Requirement.NOT_A_CA, root, ca, seal.asAuthority()));
    cases.add(
        refused(
            "âncora vencida",
            Requirement.VALIDITY,
            root.valid(now.minus(YEAR), yesterday),
            ca,
            seal));
    cases.add(
        refused(
            "âncora ainda não válida",
            Requirement.VALIDITY,
            root.valid(tomorrow, now.plus(YEAR)),
            ca,
            seal));
    cases.add(
        refused(
            "intermediária vencida",
            Requirement.VALIDITY,
            root,
            ca.valid(now.minus(YEAR), yesterday),
            seal));
    cases.add(
        refused(
            "selo vencido",
            Requirement.VALIDITY,
            root,
            ca,
            seal.valid(now.minus(YEAR), yesterday)));
    cases.add(
        refused(
            "selo ainda não válido",
            Requirement.VALIDITY,
            root,
            ca,
            seal.valid(tomorrow, now.plus(YEAR))));
    cases.add(
        refused(
            "keyUsage sem digitalSignature",
            Requirement.KEY_USAGE,
            root,
            ca,
            seal.withUsage(KeyUsage.nonRepudiation | KeyUsage.keyEncipherment)));
    cases.add(refused("sem keyUsage", Requirement.KEY_USAGE, root, ca, seal.withUsage(null)));
    return List.copyOf(cases);
  }

  private SealCertificateCase accepted(
      String name, Profile root, Profile intermediate, Profile seal) {
    return build(name, Optional.empty(), root, intermediate, seal);
  }

  private SealCertificateCase refused(
      String name, Requirement broken, Profile root, Profile intermediate, Profile seal) {
    return build(name, Optional.of(broken), root, intermediate, seal);
  }

  private SealCertificateCase build(
      String name,
      Optional<Requirement> broken,
      Profile rootProfile,
      Profile intermediateProfile,
      Profile sealProfile) {
    X500Name rootName = name("AC Raiz");
    X500Name intermediateName = name("AC Intermediária");
    X509Certificate root = issue(rootProfile, rootName, rootProfile, rootName);
    X509Certificate intermediate =
        issue(intermediateProfile, intermediateName, rootProfile, rootName);
    X509Certificate seal = issue(sealProfile, name("Selo"), intermediateProfile, intermediateName);
    return new SealCertificateCase(
        name,
        new IssuedCertificate(seal, sealProfile.keys().getPrivate()),
        List.of(seal, intermediate, root),
        broken);
  }

  private static X500Name name(String commonName) {
    return new X500Name("CN=" + commonName + " TESTE,O=okei-devtools TESTE");
  }

  private X509Certificate issue(
      Profile profile, X500Name subject, Profile issuer, X500Name issuerName) {
    PublicKey key = profile.keys().getPublic();
    try {
      X509v3CertificateBuilder builder =
          new JcaX509v3CertificateBuilder(
              issuerName,
              new BigInteger(126, random).setBit(126),
              Date.from(profile.notBefore()),
              Date.from(profile.notAfter()),
              subject,
              key);
      builder.addExtension(
          Extension.basicConstraints, true, new BasicConstraints(profile.authority()));
      // O identificador de chave é um SHA-1 previsto no perfil, e não é motivo de recusa.
      builder.addExtension(
          Extension.subjectKeyIdentifier,
          false,
          new JcaX509ExtensionUtils().createSubjectKeyIdentifier(key));
      if (profile.usage() != null) {
        builder.addExtension(Extension.keyUsage, true, new KeyUsage(profile.usage()));
      }
      builder.addExtension(
          new ASN1ObjectIdentifier(TestCertificateMarker.OID),
          false,
          new DERUTF8String(TestCertificateMarker.Origin.DEVTOOLS.id()));
      return new JcaX509CertificateConverter()
          .getCertificate(
              builder.build(
                  new JcaContentSignerBuilder(profile.signature())
                      .build(issuer.keys().getPrivate())));
    } catch (GeneralSecurityException | OperatorCreationException | CertIOException e) {
      throw new IllegalStateException("could not issue a test certificate", e);
    }
  }

  private static KeyPair rsa(int bits) {
    return keys("RSA", new RSAKeyGenParameterSpec(bits, RSAKeyGenParameterSpec.F4));
  }

  private static KeyPair ec() {
    return keys("EC", new ECGenParameterSpec("secp256r1"));
  }

  private static KeyPair keys(String algorithm, AlgorithmParameterSpec parameters) {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm);
      generator.initialize(parameters);
      return generator.generateKeyPair();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("could not generate a test key", e);
    }
  }
}
