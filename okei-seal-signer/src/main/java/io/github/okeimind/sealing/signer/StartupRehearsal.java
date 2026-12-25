package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealAlgorithm;
import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignRequest;
import io.github.okeimind.sealing.protocol.SignRequestCodec;
import io.github.okeimind.sealing.protocol.SignResponse;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Function;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/**
 * Ensaio da subida: antes de abrir a porta, um servidor igual ao de verdade atende a si mesmo em
 * loopback, com chave, certificados e registro descartáveis. A chave de selo e o registro do
 * ambiente não entram aqui.
 *
 * <p>Serve para carregar as classes do caminho inteiro. Se a carga de uma delas falha, por falta de
 * descritores por exemplo, a JVM não tenta de novo, e o processo ficaria no ar sem atender.
 */
final class StartupRehearsal {

  /** O do certificado e do pedido descartáveis; nada aqui depende do ambiente da instância. */
  private static final SealEnvironment ENVIRONMENT = SealEnvironment.SANDBOX;

  private static final int TIMEOUT_MILLIS = 30_000;
  private static final OperationalLimits LIMITS =
      new OperationalLimits(TIMEOUT_MILLIS, TIMEOUT_MILLIS, TIMEOUT_MILLIS, 2, 2, 1, 1, 2);

  private static boolean done;

  private StartupRehearsal() {}

  /** As classes são da JVM, então um ensaio completo vale para todas as instâncias dela. */
  static synchronized void oncePerJvm() {
    if (!done) {
      run();
      done = true;
    }
  }

  static void run() {
    run(DigestSigner::new, SealSignerServer.Connector.standard());
  }

  static void run(Function<SealKey, DigestSigning> signer, SealSignerServer.Connector connector) {
    char[] password = password();
    try {
      rehearse(password, signer, connector);
    } catch (IOException | GeneralSecurityException | RuntimeException e) {
      throw new StartupRefusedException("the channel did not pass its own start-up rehearsal");
    } finally {
      Arrays.fill(password, '\0');
    }
  }

  private static void rehearse(
      char[] password,
      Function<SealKey, DigestSigning> signer,
      SealSignerServer.Connector connector)
      throws IOException, GeneralSecurityException {
    Clock clock = Clock.systemUTC();
    DisposableCertificates certificates = new DisposableCertificates(clock.instant());
    KeyStore own = certificates.identity(ChannelIdentity.signer(ENVIRONMENT), password);
    ChannelTls tls = ChannelTls.of(certificates.ca(), ENVIRONMENT, clock, own, password);
    SealKey key = disposableKey(own, password);
    SignerEvents events = SignerEvents.silent(ENVIRONMENT);
    try (SignatureRecorder recorder =
        new SignatureRecorder(
            (name, content) -> {}, ENVIRONMENT, key.certificate(), clock, LIMITS)) {
      SealSignerServer server =
          SealSignerServer.start(
              new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
              tls,
              new SignRequestHandler(ENVIRONMENT, recorder, signer.apply(key), events),
              events,
              LIMITS,
              SealNetworks.none(),
              connector);
      try (server) {
        SSLContext seal =
            client(
                certificates,
                certificates.identity(ChannelIdentity.seal(ENVIRONMENT), password),
                password);
        for (String protocol : ChannelTls.PROTOCOLS) {
          requireResult(SignResult.SIGNED, exchange(server.address(), seal, protocol, request()));
        }
        // As recusas também carregam classes próprias.
        byte[] malformed = new byte[SignRequestCodec.LENGTH];
        requireResult(
            SignResult.REQUEST_REFUSED,
            exchange(server.address(), seal, ChannelTls.PROTOCOLS.getFirst(), malformed));
        requireRefused(
            server.address(), client(certificates, DisposableCertificates.emptyStore(), password));
      }
      // Só depois de fechado: a conexão recusada acaba para o cliente antes de acabar aqui.
      // Se alguma thread do servidor ainda roda, não dá para saber se ela perdeu uma classe.
      if (!server.stopped() || server.failed()) {
        throw new IllegalStateException("the rehearsal server failed");
      }
      // O aviso de falha também: se a classe dele se perdesse, o processo não sairia.
      server.noticeLostClass(new NoClassDefFoundError());
      if (!server.failed()) {
        throw new IllegalStateException("the rehearsal server did not notice the failure");
      }
      events.failed(server.awaitFailure());
    }
  }

  /** O mesmo PKCS#12 que a chave de selo usaria, com a chave descartável. */
  private static SealKey disposableKey(KeyStore store, char[] password)
      throws IOException, GeneralSecurityException {
    ByteArrayOutputStream content = new ByteArrayOutputStream();
    store.store(content, password);
    return SealKey.fromPkcs12(content.toByteArray(), 0, content.size(), password);
  }

  private static SSLContext client(
      DisposableCertificates certificates, KeyStore identity, char[] password)
      throws GeneralSecurityException {
    KeyStore trusted = DisposableCertificates.emptyStore();
    trusted.setCertificateEntry("ca", certificates.ca());
    TrustManagerFactory trust = TrustManagerFactory.getInstance("PKIX");
    trust.init(trusted);
    KeyManagerFactory keys = KeyManagerFactory.getInstance("PKIX");
    keys.init(identity, password);
    SSLContext context = SSLContext.getInstance("TLS");
    KeyManager[] managers = keys.getKeyManagers();
    context.init(managers, trust.getTrustManagers(), null);
    return context;
  }

  private static byte[] request() {
    return SignRequestCodec.encode(
        SignRequest.of(
            SealAlgorithm.RSA_PKCS1_SHA256,
            ENVIRONMENT,
            UUID.randomUUID(),
            UUID.randomUUID(),
            new byte[SealAlgorithm.RSA_PKCS1_SHA256.digestLength()]));
  }

  private static byte[] exchange(
      InetSocketAddress server, SSLContext client, String protocol, byte[] message)
      throws IOException {
    try (SSLSocket socket =
        (SSLSocket) client.getSocketFactory().createSocket(server.getAddress(), server.getPort())) {
      socket.setSoTimeout(TIMEOUT_MILLIS);
      socket.setEnabledProtocols(new String[] {protocol});
      socket.getOutputStream().write(message);
      return socket.getInputStream().readNBytes(SignResponse.MAX_SIGNATURE_LENGTH + 1);
    }
  }

  private static void requireResult(SignResult expected, byte[] response) {
    if (SignResponseCodec.decode(response).result() != expected) {
      throw new IllegalStateException("the rehearsal did not have the expected result");
    }
  }

  static void requireRefused(InetSocketAddress server, SSLContext anonymous) {
    byte[] response;
    try {
      response = exchange(server, anonymous, ChannelTls.PROTOCOLS.getFirst(), request());
    } catch (IOException e) {
      return;
    }
    if (response.length > 0) {
      throw new IllegalStateException("a client without a certificate was answered");
    }
  }

  private static char[] password() {
    byte[] bytes = new byte[16];
    new SecureRandom().nextBytes(bytes);
    return HexFormat.of().formatHex(bytes).toCharArray();
  }
}
