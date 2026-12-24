package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Uma falha no atendimento custa uma conexão. Se o laço acabar assim mesmo, o processo sai. */
class SignerAcceptLoopIT {

  private static final int LIMIT = 2;

  @TempDir Path temp;

  private SignerRig rig() {
    SignerRig rig = new SignerRig(SealEnvironment.SANDBOX, temp);
    rig.properties.put("okei.signer.max-connections", String.valueOf(LIMIT));
    rig.properties.put("okei.signer.max-handshakes", String.valueOf(LIMIT));
    rig.properties.put("okei.signer.reserved-handshakes", "1");
    rig.properties.put("okei.signer.max-handshakes-per-seal-address", "1");
    return rig;
  }

  private static void assertSigned(SignerRig rig, SSLContext seal) throws Exception {
    byte[] response = SignerRig.exchange(rig.port(), seal, rig.message());
    assertThat(SignResponseCodec.decode(response).result()).isEqualTo(SignResult.SIGNED);
  }

  /**
   * Mais falhas do que vagas de handshake: se uma só não voltasse, o pedido seguinte seria
   * recusado.
   */
  @Test
  void anErrorCreatingTheThreadCostsOneConnection() throws Exception {
    AtomicInteger failures = new AtomicInteger(LIMIT + 3);
    try (SignerRig rig = rig()) {
      rig.connector =
          real ->
              new SealSignerServer.Connector(new Failing(real.threads(), failures), real.source());
      rig.start();
      SSLContext seal = SignerRig.clientContext(rig.sealClient());

      int connections = failures.get();
      for (int i = 0; i < connections; i++) {
        try (Socket refused = new Socket("127.0.0.1", rig.port())) {
          refused.setSoTimeout(10_000);
          assertThat(SignerRig.drain(refused)).isEmpty();
        }
      }

      assertThat(failures).hasValue(0);
      assertSigned(rig, seal);
    }
  }

  @Test
  void anErrorWhileServingCostsOneConnection() throws Exception {
    try (LogCapture capture = new LogCapture();
        SignerRig rig = rig()) {
      rig.start();
      SSLContext seal = SignerRig.clientContext(rig.sealClient());
      rig.onSign =
          thread -> {
            throw new StackOverflowError("erro que não pode aparecer");
          };
      for (int i = 0; i < LIMIT + 1; i++) {
        assertThat(SignerRig.exchange(rig.port(), seal, rig.message())).hasSizeLessThan(2);
      }
      rig.onSign = thread -> {};

      assertSigned(rig, seal);
      assertThat(capture.lines).noneMatch(line -> line.contains("erro que não pode aparecer"));
    }
  }

  @Test
  void theProcessExitsWithAFailureWhenTheLoopEnds(@TempDir Path materialDirectory)
      throws Exception {
    try (SignerProcess signer = new SignerProcess(temp, materialDirectory)) {
      String testClasses =
          Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI())
              .toString();

      Process broken = signer.launch("broken", AcceptLoopBreaker.class.getName(), testClasses);

      assertThat(broken.waitFor(30, TimeUnit.SECONDS)).isTrue();
      assertThat(signer.output("broken"))
          .containsSubsequence(
              "event=signer_ready", "event=accept_loop_ended", "event=signer_stopped");
      assertThat(broken.exitValue()).isEqualTo(1);
    }
  }

  /** Falha como a JVM quando o sistema não dá mais threads. */
  private static final class Failing extends AbstractExecutorService {

    private final ExecutorService real;
    private final AtomicInteger failures;

    Failing(ExecutorService real, AtomicInteger failures) {
      this.real = real;
      this.failures = failures;
    }

    @Override
    public void execute(Runnable command) {
      if (failures.getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
        throw new OutOfMemoryError("unable to create native thread");
      }
      real.execute(command);
    }

    @Override
    public void shutdown() {
      real.shutdown();
    }

    @Override
    public List<Runnable> shutdownNow() {
      return real.shutdownNow();
    }

    @Override
    public boolean isShutdown() {
      return real.isShutdown();
    }

    @Override
    public boolean isTerminated() {
      return real.isTerminated();
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
      return real.awaitTermination(timeout, unit);
    }
  }
}
