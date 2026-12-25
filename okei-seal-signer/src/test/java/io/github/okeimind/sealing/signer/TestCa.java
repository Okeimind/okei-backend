package io.github.okeimind.sealing.signer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERUTF8String;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/** AC de teste, gerada em memória a cada execução. Serve ao canal e ao certificado de selo. */
final class TestCa {

  /** OID da marca, por literal: o teste não o lê do código que confere. */
  static final String MARKER_OID = "2.25.129685407192893312866876761888538411758";

  private static final String SHA256 = "SHA256withRSA";

  static final Instant NOT_BEFORE = Instant.parse("2020-01-01T00:00:00Z");
  static final Instant NOT_AFTER = Instant.parse("2070-01-01T00:00:00Z");

  private static final SecureRandom RANDOM = new SecureRandom();

  /** Extensão da marca, com os bytes do valor como o teste quiser. */
  record Marker(byte[] value, boolean critical) {

    static final Marker NONE = null;

    static Marker of(String origin) {
      try {
        return new Marker(new DERUTF8String(origin).getEncoded(), false);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  /** Chave com a cadeia, da folha à raiz. */
  record Issued(KeyPair keys, List<X509Certificate> chain) {

    X509Certificate certificate() {
      return chain.getFirst();
    }

    String serial() {
      byte[] bytes = certificate().getSerialNumber().toByteArray();
      return HexFormat.of().formatHex(bytes);
    }

    byte[] pkcs12(char[] password) {
      try {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry(
            "seal", keys.getPrivate(), password, chain.toArray(X509Certificate[]::new));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        store.store(out, password);
        return out.toByteArray();
      } catch (GeneralSecurityException | IOException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /** O que varia numa folha. */
  record Leaf(
      String commonName,
      List<GeneralName> names,
      Instant notAfter,
      Marker marker,
      int keyBits,
      String signature,
      boolean authority) {

    static Leaf channel(String commonName, String... uris) {
      return new Leaf(
          commonName,
          Arrays.stream(uris)
              .map(uri -> new GeneralName(GeneralName.uniformResourceIdentifier, uri))
              .toList(),
          NOT_AFTER,
          Marker.NONE,
          2048,
          SHA256,
          false);
    }

    static Leaf seal(Marker marker) {
      return new Leaf("Selo TESTE", List.of(), NOT_AFTER, marker, 2048, SHA256, false);
    }

    Leaf withNames(GeneralName... others) {
      return new Leaf(commonName, List.of(others), notAfter, marker, keyBits, signature, authority);
    }

    Leaf expiringAt(Instant instant) {
      return new Leaf(commonName, names, instant, marker, keyBits, signature, authority);
    }

    Leaf withKeyBits(int bits) {
      return new Leaf(commonName, names, notAfter, marker, bits, signature, authority);
    }

    Leaf signedWith(String algorithm) {
      return new Leaf(commonName, names, notAfter, marker, keyBits, algorithm, authority);
    }

    /** AC com os usos de um certificado de selo. */
    Leaf asAuthority() {
      return new Leaf(commonName, names, notAfter, marker, keyBits, signature, true);
    }
  }

  private final KeyPair keys;
  private final List<X509Certificate> chain;

  private TestCa(KeyPair keys, List<X509Certificate> chain) {
    this.keys = keys;
    this.chain = chain;
  }

  static TestCa root(String commonName, Marker marker) {
    return root(commonName, marker, NOT_BEFORE, NOT_AFTER);
  }

  static TestCa root(String commonName, Marker marker, Instant notBefore, Instant notAfter) {
    KeyPair keys = newKeys(2048);
    X500Name self = name(commonName);
    return new TestCa(
        keys,
        List.of(
            build(commonName, keys, self, keys, notBefore, notAfter, marker, null, SHA256, true)));
  }

  /** Outro certificado autoassinado para a mesma chave, como numa renovação da AC. */
  X509Certificate reissued(String commonName) {
    return reissued(commonName, Marker.NONE, NOT_BEFORE, NOT_AFTER);
  }

  X509Certificate reissued(String commonName, Marker marker, Instant notBefore, Instant notAfter) {
    return build(
        commonName, keys, name(commonName), keys, notBefore, notAfter, marker, null, SHA256, true);
  }

  TestCa intermediate(String commonName, Marker marker) {
    return intermediate(commonName, marker, SHA256);
  }

  TestCa intermediate(String commonName, Marker marker, String signature) {
    KeyPair own = newKeys(2048);
    return new TestCa(
        own,
        prepend(
            build(
                commonName,
                own,
                issuer(),
                keys,
                NOT_BEFORE,
                NOT_AFTER,
                marker,
                null,
                signature,
                true)));
  }

  /** A própria AC com a chave dela. */
  Issued issued() {
    return new Issued(keys, chain);
  }

  Issued issue(Leaf leaf) {
    KeyPair own = newKeys(leaf.keyBits());
    return new Issued(
        own,
        prepend(
            build(
                leaf.commonName(),
                own,
                issuer(),
                keys,
                NOT_BEFORE,
                leaf.notAfter(),
                leaf.marker(),
                leaf.names(),
                leaf.signature(),
                leaf.authority())));
  }

  X509Certificate certificate() {
    return chain.getFirst();
  }

  X509Certificate rootCertificate() {
    return chain.getLast();
  }

  private X500Name issuer() {
    return X500Name.getInstance(certificate().getSubjectX500Principal().getEncoded());
  }

  private List<X509Certificate> prepend(X509Certificate certificate) {
    List<X509Certificate> longer = new ArrayList<>();
    longer.add(certificate);
    longer.addAll(chain);
    return List.copyOf(longer);
  }

  private static X500Name name(String commonName) {
    return new X500Name("CN=" + commonName + ",O=TESTE");
  }

  /** {@code names} nulo emite uma AC; senão, uma folha. */
  private static X509Certificate build(
      String commonName,
      KeyPair subject,
      X500Name issuerName,
      KeyPair issuer,
      Instant notBefore,
      Instant notAfter,
      Marker marker,
      List<GeneralName> names,
      String signature,
      boolean authority) {
    try {
      X509v3CertificateBuilder builder =
          new JcaX509v3CertificateBuilder(
              issuerName,
              new BigInteger(126, RANDOM).setBit(126),
              Date.from(notBefore),
              Date.from(notAfter),
              name(commonName),
              subject.getPublic());
      boolean ca = names == null;
      builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(authority));
      builder.addExtension(
          Extension.keyUsage,
          true,
          new KeyUsage(ca ? KeyUsage.keyCertSign | KeyUsage.cRLSign : KeyUsage.digitalSignature));
      if (!ca && !names.isEmpty()) {
        builder.addExtension(
            Extension.subjectAlternativeName,
            false,
            new GeneralNames(names.toArray(GeneralName[]::new)));
      }
      if (marker != null) {
        builder.addExtension(
            new Extension(new ASN1ObjectIdentifier(MARKER_OID), marker.critical(), marker.value()));
      }
      return new JcaX509CertificateConverter()
          .getCertificate(builder.build(signer(signature).build(issuer.getPrivate())));
    } catch (IOException | GeneralSecurityException | OperatorCreationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** O nome do RSASSA-PSS no Bouncy Castle não existe nos provedores do JDK. */
  private static JcaContentSignerBuilder signer(String algorithm) {
    JcaContentSignerBuilder builder = new JcaContentSignerBuilder(algorithm);
    return algorithm.endsWith("MGF1") ? builder.setProvider(new BouncyCastleProvider()) : builder;
  }

  private static KeyPair newKeys(int bits) {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(bits);
      return generator.generateKeyPair();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  static Path writePem(Path file, X509Certificate... certificates) {
    StringBuilder pem = new StringBuilder();
    try {
      for (X509Certificate certificate : certificates) {
        pem.append("-----BEGIN CERTIFICATE-----\n")
            .append(
                Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                    .encodeToString(certificate.getEncoded()))
            .append("\n-----END CERTIFICATE-----\n");
      }
      return Files.writeString(file, pem);
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Senha aleatória, em ASCII. */
  static char[] newPassword() {
    byte[] bytes = new byte[24];
    RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).toCharArray();
  }
}
