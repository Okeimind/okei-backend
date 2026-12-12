package io.github.okeimind.devtools;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import java.util.Properties;

/**
 * Grava e lê o material da AC de teste num diretório.
 *
 * <p>Arquivos: {@code ca.p12} (raiz e intermediária), {@code seal.p12}, {@code seal-revoked.p12} e
 * {@code tsa.p12}, todos com a senha gerada em {@code pkcs12-password.txt}; os certificados
 * públicos em PEM ({@code *.crt}); as LCRs do momento da geração em DER ({@code *.crl}); e {@code
 * pki.properties}, com o endereço base da LCR. Em sistemas POSIX, o diretório fica com permissão
 * 700 e os arquivos com chave ou senha com 600.
 */
public final class PkiStore {

  public static final String CA_PKCS12 = "ca.p12";
  public static final String SEAL_PKCS12 = "seal.p12";
  public static final String REVOKED_SEAL_PKCS12 = "seal-revoked.p12";
  public static final String TSA_PKCS12 = "tsa.p12";
  public static final String PASSWORD_FILE = "pkcs12-password.txt";
  public static final String PROPERTIES_FILE = "pki.properties";
  public static final String ROOT_ALIAS = "root";
  public static final String INTERMEDIATE_ALIAS = "intermediate";
  public static final String SEAL_ALIAS = "seal";
  public static final String REVOKED_SEAL_ALIAS = "seal-revoked";
  public static final String TSA_ALIAS = "tsa";

  private static final String CRL_BASE_URL = "crl.base-url";
  private static final boolean POSIX =
      FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

  private PkiStore() {}

  /** Indica se o diretório já tem o material completo. */
  public static boolean exists(Path dir) {
    return List.of(
            CA_PKCS12, SEAL_PKCS12, REVOKED_SEAL_PKCS12, TSA_PKCS12, PASSWORD_FILE, PROPERTIES_FILE)
        .stream()
        .allMatch(name -> Files.isRegularFile(dir.resolve(name)));
  }

  /** Grava o material com uma senha de PKCS#12 nova, gerada aleatoriamente. */
  public static void write(TestPki pki, CrlPublisher crls, Path dir) throws IOException {
    createPrivateDirectory(dir);
    char[] password = newPassword();
    writePrivate(
        dir.resolve(PASSWORD_FILE), (new String(password) + "\n").getBytes(StandardCharsets.UTF_8));

    writeKeyStore(
        dir.resolve(CA_PKCS12),
        password,
        new Entry(ROOT_ALIAS, pki.root(), List.of(pki.root().certificate())),
        new Entry(
            INTERMEDIATE_ALIAS,
            pki.intermediate(),
            List.of(pki.intermediate().certificate(), pki.root().certificate())));
    writeKeyStore(
        dir.resolve(SEAL_PKCS12),
        password,
        new Entry(SEAL_ALIAS, pki.seal(), pki.chainOf(pki.seal())));
    writeKeyStore(
        dir.resolve(REVOKED_SEAL_PKCS12),
        password,
        new Entry(REVOKED_SEAL_ALIAS, pki.revokedSeal(), pki.chainOf(pki.revokedSeal())));
    writeKeyStore(
        dir.resolve(TSA_PKCS12), password, new Entry(TSA_ALIAS, pki.tsa(), pki.chainOf(pki.tsa())));

    writePem(dir.resolve("root.crt"), pki.root().certificate());
    writePem(dir.resolve("intermediate.crt"), pki.intermediate().certificate());
    writePem(dir.resolve("seal.crt"), pki.seal().certificate());
    writePem(dir.resolve("seal-revoked.crt"), pki.revokedSeal().certificate());
    writePem(dir.resolve("tsa.crt"), pki.tsa().certificate());
    Files.write(dir.resolve("root.crl"), crls.rootCrl());
    Files.write(dir.resolve("intermediate.crl"), crls.intermediateCrl());

    Properties properties = new Properties();
    properties.setProperty(CRL_BASE_URL, pki.crlBaseUri().toString());
    try (Writer out = Files.newBufferedWriter(dir.resolve(PROPERTIES_FILE))) {
      properties.store(out, "okei-devtools: material da AC de teste");
    }
  }

  /** Lê o material gravado por {@link #write}. */
  public static TestPki read(Path dir) throws IOException {
    if (!exists(dir)) {
      throw new IOException("Test PKI material not found in " + dir);
    }
    char[] password =
        Files.readString(dir.resolve(PASSWORD_FILE), StandardCharsets.UTF_8).strip().toCharArray();
    KeyStore ca = loadKeyStore(dir.resolve(CA_PKCS12), password);
    URI crlBaseUri = crlBaseUri(dir);
    return new TestPki(
        entry(ca, ROOT_ALIAS, password),
        entry(ca, INTERMEDIATE_ALIAS, password),
        entry(loadKeyStore(dir.resolve(SEAL_PKCS12), password), SEAL_ALIAS, password),
        entry(
            loadKeyStore(dir.resolve(REVOKED_SEAL_PKCS12), password), REVOKED_SEAL_ALIAS, password),
        entry(loadKeyStore(dir.resolve(TSA_PKCS12), password), TSA_ALIAS, password),
        crlBaseUri);
  }

  /** Endereço base da LCR gravado em {@code pki.properties}, sem abrir os PKCS#12. */
  public static URI crlBaseUri(Path dir) throws IOException {
    Properties properties = new Properties();
    try (Reader in = Files.newBufferedReader(dir.resolve(PROPERTIES_FILE))) {
      properties.load(in);
    }
    String crlBaseUrl = properties.getProperty(CRL_BASE_URL);
    if (crlBaseUrl == null) {
      throw new IOException(CRL_BASE_URL + " missing in " + dir.resolve(PROPERTIES_FILE));
    }
    return URI.create(crlBaseUrl);
  }

  private record Entry(String alias, IssuedCertificate issued, List<X509Certificate> chain) {}

  private static void writeKeyStore(Path file, char[] password, Entry... entries)
      throws IOException {
    try {
      KeyStore keyStore = KeyStore.getInstance("PKCS12");
      keyStore.load(null, null);
      for (Entry entry : entries) {
        keyStore.setKeyEntry(
            entry.alias(),
            entry.issued().privateKey(),
            password,
            entry.chain().toArray(new Certificate[0]));
      }
      createPrivateFile(file);
      try (OutputStream out = Files.newOutputStream(file)) {
        keyStore.store(out, password);
      }
    } catch (GeneralSecurityException e) {
      throw new IOException("Could not write " + file, e);
    }
  }

  private static KeyStore loadKeyStore(Path file, char[] password) throws IOException {
    try (InputStream in = Files.newInputStream(file)) {
      KeyStore keyStore = KeyStore.getInstance("PKCS12");
      keyStore.load(in, password);
      return keyStore;
    } catch (GeneralSecurityException e) {
      throw new IOException("Could not read " + file, e);
    }
  }

  private static IssuedCertificate entry(KeyStore keyStore, String alias, char[] password)
      throws IOException {
    try {
      if (!(keyStore.getKey(alias, password) instanceof PrivateKey key)
          || !(keyStore.getCertificate(alias) instanceof X509Certificate certificate)) {
        throw new IOException("Key entry " + alias + " not found");
      }
      return new IssuedCertificate(certificate, key);
    } catch (GeneralSecurityException e) {
      throw new IOException("Could not read key entry " + alias, e);
    }
  }

  private static void writePem(Path file, X509Certificate certificate) throws IOException {
    try {
      String body =
          Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
              .encodeToString(certificate.getEncoded());
      Files.writeString(
          file,
          "-----BEGIN CERTIFICATE-----\n" + body + "\n-----END CERTIFICATE-----\n",
          StandardCharsets.US_ASCII);
    } catch (GeneralSecurityException e) {
      throw new IOException("Could not encode " + file, e);
    }
  }

  private static char[] newPassword() {
    byte[] bytes = new byte[24];
    new SecureRandom().nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).toCharArray();
  }

  private static void createPrivateDirectory(Path dir) throws IOException {
    Files.createDirectories(dir);
    if (POSIX) {
      Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
    }
  }

  private static void createPrivateFile(Path file) throws IOException {
    Files.deleteIfExists(file);
    if (POSIX) {
      Files.createFile(
          file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    } else {
      Files.createFile(file);
    }
  }

  private static void writePrivate(Path file, byte[] content) throws IOException {
    createPrivateFile(file);
    Files.write(file, content);
  }
}
