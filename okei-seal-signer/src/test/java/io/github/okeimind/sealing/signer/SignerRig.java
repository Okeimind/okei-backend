package io.github.okeimind.sealing.signer;

import io.github.okeimind.devtools.SealCertificateCase;
import io.github.okeimind.sealing.protocol.SealAlgorithm;
import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignRequest;
import io.github.okeimind.sealing.protocol.SignRequestCodec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Um assinante de um ambiente, com todo o material gerado num diretório temporário, e um cliente
 * TLS de verdade para falar com ele.
 */
final class SignerRig implements AutoCloseable {

  static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");
  static final byte[] SOURCE = "dados a selar (teste)".getBytes(StandardCharsets.UTF_8);

  /** Uma AC do canal e um servidor por ambiente em cada JVM de teste: gerar RSA é o caro aqui. */
  private static final Map<SealEnvironment, TestCa> CHANNEL_CAS =
      Map.of(
          SealEnvironment.PRODUCTION, TestCa.root("AC do canal TESTE", TestCa.Marker.NONE),
          SealEnvironment.SANDBOX, TestCa.root("AC do canal TESTE", TestCa.Marker.NONE));

  private static final Map<SealEnvironment, TestCa.Issued> SERVERS =
      Map.of(
          SealEnvironment.PRODUCTION, server(SealEnvironment.PRODUCTION),
          SealEnvironment.SANDBOX, server(SealEnvironment.SANDBOX));

  private static final TestCa.Issued DEVTOOLS_SEAL = seal(TestCa.Marker.of("okei-devtools"));

  final SealEnvironment environment;
  final Path directory;
  final MutableClock clock = new MutableClock(NOW);
  final TestLog log = new TestLog();
  final TestCa channelCa;
  final SealMaterial material;
  final Map<String, String> properties = new HashMap<>();
  final AtomicInteger signings = new AtomicInteger();
  volatile Consumer<Thread> onSign = thread -> {};

  /** Troca as threads das conexões e o endereço de origem delas. */
  UnaryOperator<SealSignerServer.Connector> connector = UnaryOperator.identity();

  private SealSigner signer;

  SignerRig(SealEnvironment environment, Path directory) {
    this(environment, directory, devtoolsSeal());
  }

  SignerRig(SealEnvironment environment, Path directory, TestCa.Issued seal) {
    this.environment = environment;
    this.directory = directory;
    this.channelCa = CHANNEL_CAS.get(environment);
    this.material = SealMaterial.of(environment, seal);
    TestCa.Issued server = SERVERS.get(environment);
    char[] password = TestCa.newPassword();
    properties.putAll(
        Map.of(
            "okei.environment", "test",
            "okei.signer.profiles", "test",
            "okei.signer.environment", environment.id(),
            "okei.signer.port", "0",
            "okei.signer.certificate-serial", seal.serial(),
            "okei.signer.read-timeout-ms", "3000",
            "okei.signer.log-timeout-ms", "3000",
            "okei.signer.seal-networks", "127.0.0.1/32"));
    file("okei.signer.pfx-package-file", "seal.pkg", material.content());
    file("okei.signer.channel.key-store-file", "channel", server.pkcs12(password));
    file(
        "okei.signer.channel.key-store-password-file",
        "channel-password",
        (new String(password) + "\n").getBytes(StandardCharsets.US_ASCII));
    certificates("okei.signer.channel.ca-file", channelCa.certificate());
    certificates(anchorsProperty(environment), seal.chain().getLast());
  }

  /** Selo emitido por raiz e intermediária marcadas como as do okei-devtools. */
  static TestCa.Issued devtoolsSeal() {
    return DEVTOOLS_SEAL;
  }

  /** Um caso da tabela do okei-devtools na forma que o rig usa. */
  static TestCa.Issued issued(SealCertificateCase item) {
    return new TestCa.Issued(
        new KeyPair(item.seal().certificate().getPublicKey(), item.seal().privateKey()),
        item.chain());
  }

  private static TestCa.Issued server(SealEnvironment environment) {
    return CHANNEL_CAS
        .get(environment)
        .issue(TestCa.Leaf.channel("servidor", "urn:okei:role:seal-signer:" + environment.id()));
  }

  static TestCa.Issued seal(TestCa.Marker marker) {
    return TestCa.root("AC Raiz TESTE", marker)
        .intermediate("AC Intermediária TESTE", marker)
        .issue(TestCa.Leaf.seal(marker));
  }

  static String anchorsProperty(SealEnvironment environment) {
    return "okei.signer.anchors." + environment.id() + "-file";
  }

  void file(String property, String name, byte[] content) {
    try {
      Path file = directory.resolve(environment.id() + "-" + name);
      Files.write(file, content);
      properties.put(property, file.toString());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  void certificates(String property, X509Certificate... certificates) {
    Path file = directory.resolve(environment.id() + "-" + property + ".crt");
    properties.put(property, TestCa.writePem(file, certificates).toString());
  }

  SignerRig start() {
    signer = open();
    return this;
  }

  /** Sobe e devolve a instância, com o espião em volta do assinante. */
  SealSigner open() {
    return open(material.kms(), log, SealKey::fromPkcs12);
  }

  SealSigner open(PfxKeyPort keys, SignatureLogPort port, PfxPackage.Pkcs12Opener opener) {
    return SealSigner.start(
        SignerProperties.of(properties),
        keys,
        port,
        clock,
        new SealSigner.Parts(
            opener,
            real ->
                (algorithm, digest) -> {
                  signings.incrementAndGet();
                  onSign.accept(Thread.currentThread());
                  return real.sign(algorithm, digest);
                },
            connector.apply(SealSignerServer.Connector.standard())));
  }

  int port() {
    return signer.port();
  }

  TestCa.Issued sealClient() {
    return channelCa.issue(
        TestCa.Leaf.channel("cliente", "urn:okei:role:seal:" + environment.id()));
  }

  static byte[] digest() {
    try {
      return MessageDigest.getInstance("SHA-256").digest(SOURCE);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  SignRequest request() {
    return SignRequest.of(
        SealAlgorithm.RSA_PKCS1_SHA256,
        environment,
        UUID.randomUUID(),
        UUID.randomUUID(),
        digest());
  }

  byte[] message() {
    return SignRequestCodec.encode(request());
  }

  /** Contexto TLS do cliente; {@code client} nulo não apresenta certificado. */
  static SSLContext clientContext(TestCa.Issued client) {
    try {
      KeyManager[] keys = new KeyManager[0];
      if (client != null) {
        char[] password = TestCa.newPassword();
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry(
            "client",
            client.keys().getPrivate(),
            password,
            client.chain().toArray(X509Certificate[]::new));
        KeyManagerFactory factory = KeyManagerFactory.getInstance("PKIX");
        factory.init(store, password);
        keys = new KeyManager[] {new Insistent(factory.getKeyManagers()[0])};
      }
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(keys, new TrustManager[] {new AcceptAll()}, null);
      return context;
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalStateException(e);
    }
  }

  static SSLSocket connect(int port, SSLContext context, String... protocols) throws IOException {
    SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port);
    socket.setSoTimeout(20_000);
    if (protocols.length > 0) {
      socket.setEnabledProtocols(protocols);
    }
    return socket;
  }

  /** Manda a mensagem e devolve tudo o que veio até a conexão cair, vazio se nada veio. */
  static byte[] exchange(int port, SSLContext context, byte[] message, String... protocols)
      throws IOException {
    try (SSLSocket socket = connect(port, context, protocols)) {
      try {
        socket.getOutputStream().write(message);
        socket.getOutputStream().flush();
      } catch (IOException e) {
        // O servidor pode fechar antes de receber tudo; a resposta ainda pode estar no caminho.
      }
      return drain(socket);
    }
  }

  static byte[] drain(Socket socket) throws IOException {
    ByteArrayOutputStream received = new ByteArrayOutputStream();
    try {
      InputStream in = socket.getInputStream();
      for (int next = in.read(); next >= 0; next = in.read()) {
        received.write(next);
      }
    } catch (java.net.SocketTimeoutException e) {
      throw new AssertionError("the server kept the connection open", e);
    } catch (IOException e) {
      // Conexão derrubada: vale o que chegou.
    }
    return received.toByteArray();
  }

  @Override
  public void close() {
    if (signer != null) {
      signer.close();
    }
  }

  /** Apresenta o certificado mesmo que a AC dele não esteja entre as que o servidor pede. */
  private static final class Insistent extends javax.net.ssl.X509ExtendedKeyManager {

    private final javax.net.ssl.X509ExtendedKeyManager keys;

    Insistent(KeyManager keys) {
      this.keys = (javax.net.ssl.X509ExtendedKeyManager) keys;
    }

    private String alias() {
      return keys.getClientAliases("RSA", null)[0];
    }

    @Override
    public String chooseClientAlias(
        String[] types, java.security.Principal[] issuers, Socket socket) {
      return alias();
    }

    @Override
    public String[] getClientAliases(String type, java.security.Principal[] issuers) {
      return new String[] {alias()};
    }

    @Override
    public String[] getServerAliases(String type, java.security.Principal[] issuers) {
      return null;
    }

    @Override
    public String chooseServerAlias(String type, java.security.Principal[] issuers, Socket socket) {
      return null;
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
      return keys.getCertificateChain(alias);
    }

    @Override
    public java.security.PrivateKey getPrivateKey(String alias) {
      return keys.getPrivateKey(alias);
    }
  }

  /** O teste confere o certificado do servidor à parte, sem depender do relógio real. */
  private static final class AcceptAll extends X509ExtendedTrustManager {
    @Override
    public void checkClientTrusted(X509Certificate[] c, String a, Socket s) {}

    @Override
    public void checkServerTrusted(X509Certificate[] c, String a, Socket s) {}

    @Override
    public void checkClientTrusted(X509Certificate[] c, String a, SSLEngine e) {}

    @Override
    public void checkServerTrusted(X509Certificate[] c, String a, SSLEngine e) {}

    @Override
    public void checkClientTrusted(X509Certificate[] c, String a) {}

    @Override
    public void checkServerTrusted(X509Certificate[] c, String a) {}

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return new X509Certificate[0];
    }
  }
}
