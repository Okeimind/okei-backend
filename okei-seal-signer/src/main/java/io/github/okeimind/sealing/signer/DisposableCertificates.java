package io.github.okeimind.sealing.signer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;

/**
 * AC, servidor e cliente para o ensaio da subida ({@link StartupRehearsal}), com uma chave gerada
 * na hora e que some com ele. O JDK não tem API pública para emitir certificado, então o DER é
 * montado aqui; a chave e a assinatura são da JCA.
 */
final class DisposableCertificates {

  private static final int INTEGER = 0x02;
  private static final int BIT_STRING = 0x03;
  private static final int OCTET_STRING = 0x04;
  private static final int UTF8_STRING = 0x0C;
  private static final int GENERALIZED_TIME = 0x18;
  private static final int SEQUENCE = 0x30;
  private static final int SET = 0x31;
  private static final int EXPLICIT_VERSION = 0xA0;
  private static final int EXPLICIT_EXTENSIONS = 0xA3;
  private static final int URI_NAME = 0x86;

  private static final byte[] TRUE = hex("0101ff");
  private static final byte[] SHA256_WITH_RSA = hex("300d06092a864886f70d01010b0500");
  private static final byte[] COMMON_NAME = hex("0603550403");
  private static final byte[] SUBJECT_ALTERNATIVE_NAME = hex("0603551d11");
  private static final byte[] BASIC_CONSTRAINTS = hex("0603551d13");

  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'").withZone(ZoneOffset.UTC);
  private static final Duration MARGIN = Duration.ofDays(1);

  private final SecureRandom random = new SecureRandom();
  private final Instant now;
  private final KeyPair keys;
  private final X509Certificate ca;

  DisposableCertificates(Instant now) throws GeneralSecurityException {
    this.now = now;
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(CertificateStrength.MIN_RSA_BITS);
    this.keys = generator.generateKeyPair();
    this.ca = issue("ca", extension(BASIC_CONSTRAINTS, der(SEQUENCE, TRUE)));
  }

  X509Certificate ca() {
    return ca;
  }

  /** Um {@code KeyStore} com a chave e um certificado da AC com a identidade dada. */
  KeyStore identity(ChannelIdentity identity, char[] password) throws GeneralSecurityException {
    byte[] uri = identity.uri().getBytes(StandardCharsets.US_ASCII);
    X509Certificate certificate =
        issue("leaf", extension(SUBJECT_ALTERNATIVE_NAME, der(SEQUENCE, der(URI_NAME, uri))));
    KeyStore store = emptyStore();
    store.setKeyEntry(
        "disposable", keys.getPrivate(), password, new Certificate[] {certificate, ca});
    return store;
  }

  static KeyStore emptyStore() throws GeneralSecurityException {
    try {
      KeyStore store = KeyStore.getInstance("PKCS12");
      store.load(null, null);
      return store;
    } catch (java.io.IOException e) {
      throw new GeneralSecurityException("the in-memory key store could not be created");
    }
  }

  private X509Certificate issue(String subject, byte[] extension) throws GeneralSecurityException {
    byte[] serial = new byte[8];
    random.nextBytes(serial);
    // Positivo e sem zero sobrando à esquerda.
    serial[0] = (byte) (serial[0] & 0x3F | 0x40);
    byte[] body =
        der(
            SEQUENCE,
            der(EXPLICIT_VERSION, der(INTEGER, new byte[] {2})),
            der(INTEGER, serial),
            SHA256_WITH_RSA,
            name("ca"),
            der(SEQUENCE, time(now.minus(MARGIN)), time(now.plus(MARGIN))),
            name(subject),
            keys.getPublic().getEncoded(),
            der(EXPLICIT_EXTENSIONS, der(SEQUENCE, extension)));
    Signature signature = Signature.getInstance("SHA256withRSA");
    signature.initSign(keys.getPrivate());
    signature.update(body);
    byte[] certificate =
        der(SEQUENCE, body, SHA256_WITH_RSA, der(BIT_STRING, new byte[1], signature.sign()));
    return (X509Certificate)
        CertificateFactory.getInstance("X.509")
            .generateCertificate(new ByteArrayInputStream(certificate));
  }

  private static byte[] name(String commonName) {
    byte[] text = commonName.getBytes(StandardCharsets.US_ASCII);
    return der(SEQUENCE, der(SET, der(SEQUENCE, COMMON_NAME, der(UTF8_STRING, text))));
  }

  private static byte[] time(Instant instant) {
    return der(GENERALIZED_TIME, TIME.format(instant).getBytes(StandardCharsets.US_ASCII));
  }

  private static byte[] extension(byte[] oid, byte[] value) {
    return der(SEQUENCE, oid, der(OCTET_STRING, value));
  }

  /** Tipo, tamanho e conteúdo; o tamanho cabe em dois bytes. */
  private static byte[] der(int tag, byte[]... parts) {
    ByteArrayOutputStream content = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      content.writeBytes(part);
    }
    int length = content.size();
    ByteArrayOutputStream encoded = new ByteArrayOutputStream();
    encoded.write(tag);
    if (length < 0x80) {
      encoded.write(length);
    } else {
      encoded.write(0x82);
      encoded.write(length >> 8);
      encoded.write(length);
    }
    encoded.writeBytes(content.toByteArray());
    return encoded.toByteArray();
  }

  private static byte[] hex(String text) {
    return HexFormat.of().parseHex(text);
  }
}
