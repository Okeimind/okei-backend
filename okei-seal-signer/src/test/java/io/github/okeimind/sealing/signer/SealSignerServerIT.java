package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.Signature;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/** O servidor visto por um cliente TLS de verdade, com bytes montados pelo teste. */
class SealSignerServerIT {

  /** Teto de cada caso que espera uma conexão cair; bem acima do prazo de leitura do servidor. */
  private static final Duration CAP = Duration.ofSeconds(15);

  private static final int READ_TIMEOUT = 1_500;

  @TempDir static Path temp;
  private static Map<SealEnvironment, SignerRig> rigs;
  private static Map<SealEnvironment, SSLContext> clients;

  @BeforeAll
  static void start() {
    rigs =
        Map.of(
            SealEnvironment.PRODUCTION, rig(SealEnvironment.PRODUCTION),
            SealEnvironment.SANDBOX, rig(SealEnvironment.SANDBOX));
    clients =
        Map.of(
            SealEnvironment.PRODUCTION, client(SealEnvironment.PRODUCTION),
            SealEnvironment.SANDBOX, client(SealEnvironment.SANDBOX));
  }

  private static SignerRig rig(SealEnvironment environment) {
    SignerRig rig = new SignerRig(environment, temp);
    rig.properties.put("okei.signer.read-timeout-ms", String.valueOf(READ_TIMEOUT));
    return rig.start();
  }

  private static SSLContext client(SealEnvironment environment) {
    return SignerRig.clientContext(rigs.get(environment).sealClient());
  }

  @AfterAll
  static void stop() {
    rigs.values().forEach(SignerRig::close);
  }

  @BeforeEach
  void reset() {
    rigs.values()
        .forEach(rig -> {
          rig.log.objects.clear();
          rig.signings.set(0);
          rig.onSign = thread -> {};
        });
  }

  private static byte[] send(SealEnvironment environment, byte[] message) {
    return assertTimeoutPreemptively(
        CAP,
        () -> SignerRig.exchange(rigs.get(environment).port(), clients.get(environment), message));
  }

  private static void assertNothingSigned(SignerRig rig, byte[] response) {
    // Vazio quando a conexão caiu antes; senão, só o byte de recusa.
    assertThat(response.length).isLessThanOrEqualTo(1);
    if (response.length == 1) {
      assertThat(SignResponseCodec.decode(response).result()).isEqualTo(SignResult.REQUEST_REFUSED);
    }
    assertThat(rig.signings).hasValue(0);
    assertThat(rig.log.objects).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(SealEnvironment.class)
  void validRequestIsSignedAndRecorded(SealEnvironment environment) throws Exception {
    SignerRig rig = rigs.get(environment);

    byte[] signature = SignResponseCodec.decode(send(environment, rig.message())).signature();

    Signature verifier = Signature.getInstance("SHA256withRSA");
    verifier.initVerify(rig.material.certificate().getPublicKey());
    verifier.update(SignerRig.SOURCE);
    assertThat(verifier.verify(signature)).isTrue();
    assertThat(rig.signings).hasValue(1);
    assertThat(rig.log.objects).hasSize(1);
  }

  static Stream<Arguments> refused() {
    byte[] valid = rigs.get(SealEnvironment.PRODUCTION).message();
    byte[] pdf = new byte[1 << 20];
    byte[] header = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(header, 0, pdf, 0, header.length);
    byte[] validThenPdf = Arrays.copyOf(valid, 1 << 20);
    return Stream.of(
        Arguments.of("fixo menos 1", Arrays.copyOf(valid, 66)),
        Arguments.of("fixo mais 1", Arrays.copyOf(valid, 68)),
        Arguments.of("o dobro", Arrays.copyOf(valid, 134)),
        Arguments.of("1 MiB de PDF", pdf),
        Arguments.of("1 MiB que começa com um pedido válido", validThenPdf),
        Arguments.of("versão 2", with(valid, 0, 2)),
        Arguments.of("algoritmo desconhecido", with(valid, 1, 2)),
        Arguments.of("ambiente desconhecido", with(valid, 2, 2)));
  }

  private static byte[] with(byte[] message, int offset, int value) {
    byte[] changed = message.clone();
    changed[offset] = (byte) value;
    return changed;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource
  void refused(String name, byte[] message) {
    byte[] response = send(SealEnvironment.PRODUCTION, message);

    assertNothingSigned(rigs.get(SealEnvironment.PRODUCTION), response);
  }

  @ParameterizedTest
  @EnumSource(SealEnvironment.class)
  void requestOfTheOtherEnvironmentIsRefused(SealEnvironment environment) {
    SealEnvironment other =
        environment == SealEnvironment.PRODUCTION
            ? SealEnvironment.SANDBOX
            : SealEnvironment.PRODUCTION;

    byte[] response = send(environment, rigs.get(other).message());

    assertNothingSigned(rigs.get(environment), response);
    assertThat(response).hasSize(1);
  }

  @Test
  void halfARequestFollowedBySilenceDropsTheConnection() throws Exception {
    SignerRig rig = rigs.get(SealEnvironment.PRODUCTION);
    try (LogCapture capture = new LogCapture()) {
      byte[] response = send(SealEnvironment.PRODUCTION, Arrays.copyOf(rig.message(), 33));

      assertNothingSigned(rig, response);
      capture.await("reason=READ_TIMEOUT");
    }
  }

  /** Um byte por vez não renova o prazo da leitura. */
  @Test
  void slowRequestDoesNotOutliveTheDeadline() {
    SignerRig rig = rigs.get(SealEnvironment.PRODUCTION);
    byte[] message = rig.message();
    List<Integer> sent = new ArrayList<>();

    byte[] response =
        assertTimeoutPreemptively(
            CAP,
            () -> {
              try (SSLSocket socket =
                  SignerRig.connect(rig.port(), clients.get(SealEnvironment.PRODUCTION))) {
                try {
                  for (byte next : message) {
                    socket.getOutputStream().write(next);
                    socket.getOutputStream().flush();
                    sent.add(1);
                    Thread.sleep(READ_TIMEOUT / 10);
                  }
                } catch (IOException e) {
                  return new byte[0];
                }
                return SignerRig.drain(socket);
              }
            });

    assertNothingSigned(rig, response);
    assertThat(sent.size()).isLessThan(message.length);
  }

  /** Conexão TCP que nunca começa o TLS, muda ou aos poucos, também cai no prazo. */
  @Test
  void aConnectionThatNeverFinishesTheHandshakeIsDropped() {
    SignerRig rig = rigs.get(SealEnvironment.PRODUCTION);

    assertTimeoutPreemptively(
        CAP,
        () -> {
          try (Socket silent = new Socket("127.0.0.1", rig.port());
              Socket dripping = new Socket("127.0.0.1", rig.port())) {
            silent.setSoTimeout(10_000);
            assertThat(SignerRig.drain(silent)).hasSizeLessThan(64);

            // Cabeçalho de um registro de handshake de 256 bytes que nunca se completa.
            dripping.setSoTimeout(10_000);
            assertThat(dripsUntilDropped(dripping)).isTrue();
          }
        });
    assertThat(rig.signings).hasValue(0);
  }

  private static boolean dripsUntilDropped(Socket socket) throws InterruptedException {
    byte[] record = new byte[261];
    record[0] = 0x16;
    record[1] = 0x03;
    record[2] = 0x01;
    record[3] = 0x01;
    try {
      for (byte next : record) {
        socket.getOutputStream().write(next);
        Thread.sleep(READ_TIMEOUT / 10);
      }
      return false;
    } catch (IOException e) {
      return true;
    }
  }

  /** Aqui quem ocupa as vagas é o próprio {@code seal}, já autenticado e parado. */
  @Test
  void connectionsAboveTheLimitAreClosedAndTheLimitComesBack(@TempDir Path other) throws Exception {
    try (LogCapture capture = new LogCapture();
        SignerRig rig = new SignerRig(SealEnvironment.SANDBOX, other)) {
      rig.properties.put("okei.signer.max-connections", "2");
      rig.properties.put("okei.signer.read-timeout-ms", "9000");
      rig.start();
      SSLContext seal = SignerRig.clientContext(rig.sealClient());
      List<SSLSocket> idle = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        SSLSocket socket = SignerRig.connect(rig.port(), seal);
        socket.startHandshake();
        idle.add(socket);
      }
      // O servidor toma a vaga logo depois do handshake, e o cliente pode chegar antes disso.
      for (int i = 0; i < 50 && !refusedByTheLimit(capture); i++) {
        tryExchange(rig, seal);
      }
      assertThat(refusedByTheLimit(capture)).isTrue();
      assertThat(tryExchange(rig, seal)).isEmpty();
      for (SSLSocket socket : idle) {
        socket.close();
      }

      byte[] response =
          assertTimeoutPreemptively(
              CAP,
              () -> {
                byte[] received = new byte[0];
                while (received.length == 0) {
                  received = tryExchange(rig, seal);
                }
                return received;
              });

      assertThat(SignResponseCodec.decode(response).result()).isEqualTo(SignResult.SIGNED);
    }
  }

  private static boolean refusedByTheLimit(LogCapture capture) {
    return capture.lines.stream().anyMatch(line -> line.contains("reason=CONNECTION_LIMIT"));
  }

  private static byte[] tryExchange(SignerRig rig, SSLContext seal) throws InterruptedException {
    try {
      return SignerRig.exchange(rig.port(), seal, rig.message());
    } catch (IOException e) {
      Thread.sleep(50);
      return new byte[0];
    }
  }

  @Test
  void theHandlerRunsInAPlatformThread() {
    SignerRig rig = rigs.get(SealEnvironment.PRODUCTION);
    AtomicReference<Thread> thread = new AtomicReference<>();
    rig.onSign = thread::set;

    send(SealEnvironment.PRODUCTION, rig.message());

    assertThat(thread.get()).isNotNull();
    assertThat(thread.get().isVirtual()).isFalse();
  }
}
