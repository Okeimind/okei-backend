package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.net.SocketImpl;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Uma classe que se perde em cada ponto do atendimento: na aceitação, na leitura e no fechamento,
 * que acontece onde ninguém lê a exceção. O servidor precisa saber e devolver a vaga. Só há uma
 * vaga de cada tipo.
 */
class LostClassNoticeTest {

  /** O que a leitura do socket lança. */
  private interface ReadFailure {
    void raise() throws IOException;
  }

  @TempDir Path temp;

  private SignerRig rig;
  private SSLContext seal;

  /** Em que ponto o fechamento falha. */
  private volatile BooleanSupplier fails = () -> false;

  private volatile ReadFailure onRead = () -> {};
  private volatile boolean sourceFails;

  @BeforeEach
  void prepare() {
    rig = new SignerRig(SealEnvironment.SANDBOX, temp);
    rig.properties.put("okei.signer.max-connections", "1");
    rig.properties.put("okei.signer.max-handshakes-per-seal-address", "1");
    rig.properties.put("okei.signer.handshake-timeout-ms", "1000");
    rig.connector =
        real ->
            new SealSignerServer.Connector(
                real.threads(),
                socket -> {
                  if (sourceFails) {
                    throw lost();
                  }
                  return real.source().apply(socket);
                },
                new TestListeners(this::breakable));
    seal = SignerRig.clientContext(rig.sealClient());
  }

  @AfterEach
  void stop() {
    repair();
    rig.close();
  }

  @Test
  void inTheAcceptLoop() throws Exception {
    sourceFails = true;
    rig.start();

    tryExchange();

    assertFailedAndStillServing();
  }

  /**
   * No handshake e na leitura do pedido, como erro direto e como causa de um {@code IOException}.
   */
  @ParameterizedTest
  @CsvSource({"handshake, false", "handshake, true", "serve, false", "serve, true"})
  void whileReading(String method, boolean asCause) throws Exception {
    onRead =
        () -> {
          if (isRunning(method)) {
            if (asCause) {
              throw new IOException("leitura", lost());
            }
            throw lost();
          }
        };
    rig.start();

    tryExchange();

    assertFailedAndStillServing();
  }

  private void tryExchange() throws Exception {
    try {
      assertThat(SignerRig.exchange(rig.port(), seal, rig.message())).hasSizeLessThan(2);
    } catch (IOException e) {
      // Conexão derrubada.
    }
  }

  /** Um byte por vez, para o prazo total vencer antes do prazo de cada leitura. */
  @Test
  void inTheDeadlineTask() throws Exception {
    fails = () -> Thread.currentThread().getName().equals("seal-signer-deadline");
    rig.start();

    try (Socket slow = new Socket("127.0.0.1", rig.port())) {
      byte[] hello = {22, 3, 1, 2, 0, 1};
      for (int i = 0; i < 100; i++) {
        slow.getOutputStream().write(i < hello.length ? hello[i] : 0);
        Thread.sleep(100);
      }
    } catch (IOException e) {
      // Derrubada no prazo.
    }

    assertFailedAndStillServing();
  }

  /** Antes e depois de o certificado ser aceito: a vaga de handshake e a de pedido. */
  @Test
  void inTheReleaseOfTheConnection() throws Exception {
    fails = () -> isRunning("release");
    rig.start();

    try (Socket plain = new Socket("127.0.0.1", rig.port())) {
      plain.setSoTimeout(10_000);
      plain.getOutputStream().write("GET / HTTP/1.1".getBytes(StandardCharsets.US_ASCII));
      SignerRig.drain(plain);
    }
    assertSigned();
    assertSigned();

    assertFailedAndStillServing();
  }

  /** A conexão cai no meio do pedido, e o fechamento do canal TLS falha em seguida. */
  @Test
  void afterAnotherFailureOfTheConnection() throws Exception {
    fails = () -> isRunning("serve");
    rig.start();

    try (SSLSocket cut = SignerRig.connect(rig.port(), seal)) {
      cut.startHandshake();
      cut.getOutputStream().write(new byte[] {1, 1, 0});
      cut.getOutputStream().flush();
      cut.setSoLinger(true, 0);
    }

    assertFailedAndStillServing();
  }

  private void assertFailedAndStillServing() throws Exception {
    SealSignerServer server =
        (SealSignerServer) Reflection.read(Reflection.read(rig, "signer"), "server");
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!server.failed() && System.nanoTime() < end) {
      Thread.sleep(20);
    }
    assertThat(server.failed()).isTrue();
    assertThat(server.awaitFailure()).isEqualTo(SealSignerServer.Failure.CLASS_LOADING);
    repair();
    assertSigned();
  }

  private void repair() {
    fails = () -> false;
    onRead = () -> {};
    sourceFails = false;
  }

  private static NoClassDefFoundError lost() {
    return new NoClassDefFoundError("nao-aparece");
  }

  /** A vaga única volta logo depois de o cliente ver o fim da conexão anterior. */
  private void assertSigned() throws Exception {
    byte[] response = new byte[0];
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (response.length < 2 && System.nanoTime() < end) {
      try {
        response = SignerRig.exchange(rig.port(), seal, rig.message());
      } catch (IOException e) {
        Thread.sleep(50);
      }
    }
    assertThat(response).hasSizeGreaterThan(1);
    assertThat(SignResponseCodec.decode(response).result()).isEqualTo(SignResult.SIGNED);
  }

  private static boolean isRunning(String method) {
    return StackWalker.getInstance()
        .walk(frames ->
            frames
                .filter(frame -> frame.getClassName().endsWith("SealSignerServer$Connection"))
                .findFirst())
        .filter(frame -> frame.getMethodName().contains(method))
        .isPresent();
  }

  /** Lê e fecha de verdade, e falha quando o teste manda. */
  private final class BreakableSocket extends Socket {

    BreakableSocket() throws IOException {
      super((SocketImpl) null);
    }

    @Override
    public InputStream getInputStream() throws IOException {
      return new FilterInputStream(super.getInputStream()) {
        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
          onRead.raise();
          return super.read(buffer, offset, length);
        }
      };
    }

    @Override
    public void close() throws IOException {
      super.close();
      if (fails.getAsBoolean()) {
        throw lost();
      }
    }
  }

  private Socket breakable() {
    try {
      return new BreakableSocket();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
