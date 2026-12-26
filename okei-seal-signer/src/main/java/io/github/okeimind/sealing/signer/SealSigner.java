package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.function.UnaryOperator;

/**
 * Uma instância do assinante, de um ambiente só. A subida confere tudo antes de abrir a porta, na
 * ordem: modo local, limites, blocos do {@code seal}, adaptadores, âncoras, material do canal,
 * pacote do PFX, cadeia do certificado de selo e o {@link StartupRehearsal}. Qualquer recusa sai
 * como {@link StartupRefusedException} e nada fica escutando.
 *
 * <p>O KMS é chamado uma vez, na abertura do pacote. Depois dela, uma falha do KMS não afeta as
 * assinaturas.
 */
public final class SealSigner implements AutoCloseable {

  static final String ENVIRONMENT = "okei.signer.environment";
  static final String BIND_ADDRESS = "okei.signer.bind-address";
  static final String PORT = "okei.signer.port";
  static final String PACKAGE_FILE = "okei.signer.pfx-package-file";
  static final String CERTIFICATE_SERIAL = "okei.signer.certificate-serial";

  private final SealSignerServer server;
  private final SignatureRecorder recorder;
  private final SignerEvents events;

  private SealSigner(SealSignerServer server, SignatureRecorder recorder, SignerEvents events) {
    this.server = server;
    this.recorder = recorder;
    this.events = events;
  }

  /** Sobe com os adaptadores escolhidos na configuração e o relógio do sistema. */
  public static SealSigner start(SignerProperties properties) {
    Deployment deployment = Deployment.from(properties);
    return start(
        properties,
        SignerAdapters.keys(properties, deployment),
        SignerAdapters.log(properties, deployment),
        Clock.systemUTC());
  }

  /** Sobe com as portas dadas. Um adaptador {@link LocalOnly} só é aceito no modo local. */
  public static SealSigner start(
      SignerProperties properties, PfxKeyPort keys, SignatureLogPort log, Clock clock) {
    return start(properties, keys, log, clock, Parts.standard());
  }

  /** O que o teste troca para observar ou quebrar a instância. */
  record Parts(
      PfxPackage.Pkcs12Opener opener,
      UnaryOperator<DigestSigning> signing,
      SealSignerServer.Connector connector) {

    static Parts standard() {
      return new Parts(
          SealKey::fromPkcs12, UnaryOperator.identity(), SealSignerServer.Connector.standard());
    }
  }

  static SealSigner start(
      SignerProperties properties,
      PfxKeyPort keys,
      SignatureLogPort log,
      Clock clock,
      Parts parts) {
    Deployment deployment = Deployment.from(properties);
    SealEnvironment environment = environment(properties);
    OperationalLimits limits = OperationalLimits.from(properties, deployment);
    SealNetworks seal = SealNetworks.from(properties, deployment);
    SignerAdapters.requireAllowed(deployment, keys, log);
    AnchorPolicy anchors = AnchorPolicy.from(properties, deployment, environment);
    ChannelTls tls = ChannelTls.from(properties, environment, clock);
    InetSocketAddress address = address(properties);
    SealKey key = openKey(properties, environment, keys, parts.opener());
    anchors.requireAccepted(key.chain(), clock.instant());
    StartupRehearsal.oncePerJvm();

    SignerEvents events = new SignerEvents(environment);
    SignatureRecorder recorder =
        new SignatureRecorder(log, environment, key.certificate(), clock, limits);
    SignRequestHandler handler =
        new SignRequestHandler(
            environment, recorder, parts.signing().apply(new DigestSigner(key)), events);
    try {
      SealSignerServer server =
          SealSignerServer.start(address, tls, handler, events, limits, seal, parts.connector());
      events.ready(server.address().getPort());
      return new SealSigner(server, recorder, events);
    } catch (IOException e) {
      recorder.close();
      throw new StartupRefusedException("could not listen on the configured address and port");
    }
  }

  private static SealEnvironment environment(SignerProperties properties) {
    String value = properties.required(ENVIRONMENT);
    return Arrays.stream(SealEnvironment.values())
        .filter(environment -> environment.id().equals(value))
        .findFirst()
        .orElseThrow(
            () -> new StartupRefusedException(ENVIRONMENT + " must be production or sandbox"));
  }

  private static InetSocketAddress address(SignerProperties properties) {
    String port = properties.required(PORT);
    if (!port.matches("[0-9]{1,5}") || Integer.parseInt(port) > 0xFFFF) {
      throw new StartupRefusedException(PORT + " must be a port number");
    }
    try {
      // Só endereço literal: o processo não resolve nomes.
      InetAddress address =
          InetAddress.ofLiteral(properties.optional(BIND_ADDRESS).orElse("127.0.0.1"));
      return new InetSocketAddress(address, Integer.parseInt(port));
    } catch (IllegalArgumentException e) {
      throw new StartupRefusedException(BIND_ADDRESS + " must be an IP address");
    }
  }

  private static SealKey openKey(
      SignerProperties properties,
      SealEnvironment environment,
      PfxKeyPort keys,
      PfxPackage.Pkcs12Opener opener) {
    String serial = properties.required(CERTIFICATE_SERIAL);
    if (!CertificateId.SERIAL.matcher(serial).matches()) {
      throw new StartupRefusedException(
          CERTIFICATE_SERIAL + " must be 1 to 20 bytes in lowercase hexadecimal");
    }
    Path file = properties.requiredPath(PACKAGE_FILE);
    byte[] content;
    try (InputStream in = Files.newInputStream(file)) {
      content = in.readNBytes(PfxPackage.MAX_LENGTH + 1);
    } catch (IOException e) {
      throw new StartupRefusedException(PACKAGE_FILE + " could not be read");
    }
    SealKey key = PfxPackage.open(content, environment, serial, keys, opener);
    if (!key.certificate().serial().equals(serial)) {
      throw new StartupRefusedException(
          "the certificate in the PFX package does not have the serial in " + CERTIFICATE_SERIAL);
    }
    return key;
  }

  /** Porta em que o processo escuta. */
  public int port() {
    return address().getPort();
  }

  InetSocketAddress address() {
    return server.address();
  }

  /**
   * Só volta se a instância não tiver mais como atender. A parada não conta como falha, mas uma
   * classe perdida durante ela conta.
   */
  void awaitFailure() {
    events.failed(server.awaitFailure());
  }

  @Override
  public void close() {
    server.close();
    recorder.close();
    events.stopped();
  }
}
