package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.PKIXBuilderParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CertSelector;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Set;
import javax.net.ssl.CertPathTrustManagerParameters;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * TLS do canal, com certificado dos dois lados. O cliente precisa de uma cadeia até a AC do canal
 * do ambiente, conferida pelo validador do JDK na hora do {@link Clock}, e da identidade de {@link
 * ChannelIdentity}.
 *
 * <p>Cada conexão usa um {@link SSLContext} novo. Assim não há retomada de sessão, que pularia a
 * conferência do certificado, e a validade é vista no instante da conexão.
 */
final class ChannelTls {

  static final String KEY_STORE_FILE = "okei.signer.channel.key-store-file";
  static final String KEY_STORE_PASSWORD_FILE = "okei.signer.channel.key-store-password-file";
  static final String CA_FILE = "okei.signer.channel.ca-file";

  static final List<String> PROTOCOLS = List.of("TLSv1.3", "TLSv1.2");
  private static final int MAX_PASSWORD_BYTES = 1024;

  private final KeyManager[] ownIdentity;
  private final X509Certificate ca;
  private final ChannelIdentity client;
  private final Clock clock;

  private ChannelTls(
      KeyManager[] ownIdentity, X509Certificate ca, ChannelIdentity client, Clock clock) {
    this.ownIdentity = ownIdentity;
    this.ca = ca;
    this.client = client;
    this.clock = clock;
  }

  /** Lê o material do canal e confere que o certificado do servidor é o deste papel e ambiente. */
  static ChannelTls from(SignerProperties properties, SealEnvironment environment, Clock clock) {
    List<X509Certificate> cas = CertificateFiles.read(CA_FILE, properties.requiredPath(CA_FILE));
    if (cas.size() != 1) {
      throw new StartupRefusedException(CA_FILE + " must have exactly one certificate");
    }
    requireValid(cas.getFirst(), clock);
    Path keyStoreFile = properties.requiredPath(KEY_STORE_FILE);
    char[] password = password(properties.requiredPath(KEY_STORE_PASSWORD_FILE));
    try (InputStream in = Files.newInputStream(keyStoreFile)) {
      KeyStore keyStore = KeyStore.getInstance("PKCS12");
      keyStore.load(in, password);
      requireOwnIdentity(keyStore, ChannelIdentity.signer(environment));
      return of(cas.getFirst(), environment, clock, keyStore, password);
    } catch (IOException | GeneralSecurityException e) {
      throw new StartupRefusedException(KEY_STORE_FILE + " could not be opened");
    } finally {
      Arrays.fill(password, '\0');
    }
  }

  static ChannelTls of(
      X509Certificate ca, SealEnvironment environment, Clock clock, KeyStore own, char[] password)
      throws GeneralSecurityException {
    KeyManagerFactory factory = KeyManagerFactory.getInstance("PKIX");
    factory.init(own, password);
    return new ChannelTls(factory.getKeyManagers(), ca, ChannelIdentity.seal(environment), clock);
  }

  /** O validador do JDK não confere a validade da âncora, então ela é vista aqui. */
  private static void requireValid(X509Certificate ca, Clock clock) {
    try {
      ca.checkValidity(Date.from(clock.instant()));
    } catch (CertificateException e) {
      throw new StartupRefusedException(CA_FILE + " has a certificate outside its validity");
    }
  }

  private static void requireOwnIdentity(KeyStore keyStore, ChannelIdentity expected)
      throws GeneralSecurityException {
    List<String> keys = new ArrayList<>();
    for (String alias : Collections.list(keyStore.aliases())) {
      if (keyStore.isKeyEntry(alias)) {
        keys.add(alias);
      }
    }
    if (keys.size() != 1
        || !(keyStore.getCertificate(keys.getFirst()) instanceof X509Certificate own)
        || !expected.matches(own)) {
      throw new StartupRefusedException(
          KEY_STORE_FILE + " must have one key, with the seal-signer identity of this environment");
    }
  }

  private static char[] password(Path file) {
    byte[] bytes = null;
    try (InputStream in = Files.newInputStream(file)) {
      bytes = in.readNBytes(MAX_PASSWORD_BYTES);
      int length = bytes.length;
      while (length > 0 && (bytes[length - 1] == '\n' || bytes[length - 1] == '\r')) {
        length--;
      }
      char[] password = new char[length];
      for (int i = 0; i < length; i++) {
        if (bytes[i] < 0x20 || bytes[i] > 0x7E) {
          throw new StartupRefusedException(
              KEY_STORE_PASSWORD_FILE + " must have printable ASCII only");
        }
        password[i] = (char) bytes[i];
      }
      return password;
    } catch (IOException e) {
      throw new StartupRefusedException(KEY_STORE_PASSWORD_FILE + " could not be read");
    } finally {
      if (bytes != null) {
        Arrays.fill(bytes, (byte) 0);
      }
    }
  }

  /** Lado servidor do TLS sobre a conexão aceita, ainda sem handshake. */
  SSLSocket wrap(Socket accepted) throws IOException, GeneralSecurityException {
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(ownIdentity, new TrustManager[] {new SealOnly(pkix(), ca, client)}, null);
    SSLSocket socket =
        (SSLSocket) context.getSocketFactory().createSocket(accepted, (InputStream) null, true);
    SSLParameters parameters = socket.getSSLParameters();
    parameters.setProtocols(PROTOCOLS.toArray(String[]::new));
    parameters.setNeedClientAuth(true);
    socket.setSSLParameters(parameters);
    return socket;
  }

  private X509ExtendedTrustManager pkix() throws GeneralSecurityException {
    PKIXBuilderParameters parameters =
        new PKIXBuilderParameters(Set.of(new TrustAnchor(ca, null)), new X509CertSelector());
    parameters.setRevocationEnabled(false);
    parameters.setDate(Date.from(clock.instant()));
    TrustManagerFactory factory = TrustManagerFactory.getInstance("PKIX");
    factory.init(new CertPathTrustManagerParameters(parameters));
    return (X509ExtendedTrustManager) factory.getTrustManagers()[0];
  }

  /** Validador do JDK e, depois dele, a identidade do {@code seal} e a força do certificado. */
  private static final class SealOnly extends X509ExtendedTrustManager {

    private final X509ExtendedTrustManager pkix;
    private final X509Certificate ca;
    private final ChannelIdentity client;

    SealOnly(X509ExtendedTrustManager pkix, X509Certificate ca, ChannelIdentity client) {
      this.pkix = pkix;
      this.ca = ca;
      this.client = client;
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      pkix.checkClientTrusted(chain, authType, socket);
      requireSeal(chain);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      pkix.checkClientTrusted(chain, authType, engine);
      requireSeal(chain);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      pkix.checkClientTrusted(chain, authType);
      requireSeal(chain);
    }

    private void requireSeal(X509Certificate[] chain) throws CertificateException {
      if (!client.matches(chain[0])) {
        throw new CertificateException("client identity refused");
      }
      if (!CertificateStrength.hasStrongRsaKey(chain[0])) {
        throw new CertificateException("client key refused");
      }
      for (X509Certificate certificate : chain) {
        // A autoassinatura da AC não é conferida por ninguém: ela já é a âncora.
        if (!certificate.equals(ca) && !CertificateStrength.hasStrongSignature(certificate)) {
          throw new CertificateException("client certificate signature refused");
        }
      }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      throw new CertificateException("this side is never a client");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      throw new CertificateException("this side is never a client");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      throw new CertificateException("this side is never a client");
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return pkix.getAcceptedIssuers();
    }
  }
}
