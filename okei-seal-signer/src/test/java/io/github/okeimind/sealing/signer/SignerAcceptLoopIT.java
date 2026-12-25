package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Uma falha no atendimento custa uma conexão. Se o laço acabar assim mesmo, o processo sai. */
class SignerAcceptLoopIT {

  private static final int LIMIT = 2;

  /** Pouco acima do que o processo usa parado. */
  private static final int DESCRIPTORS = 32;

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
   * recusado. Cada uma é contada, e o laço faz uma pausa antes de tentar de novo: com o sistema sem
   * recursos ele giraria à toa.
   */
  @Test
  void anErrorCreatingTheThreadCostsOneConnection() throws Exception {
    AtomicInteger failures = new AtomicInteger(LIMIT + 18);
    LongAdder counter =
        HandshakeMetrics.counters(SealEnvironment.SANDBOX).get(HandshakeRefusal.NOT_ATTENDED);
    long before = counter.sum();
    try (SignerRig rig = rig()) {
      rig.connector =
          real ->
              new SealSignerServer.Connector(
                  new Failing(real.threads(), failures), real.source(), real.listeners());
      rig.start();
      SSLContext seal = SignerRig.clientContext(rig.sealClient());

      int connections = failures.get();
      long start = System.nanoTime();
      for (int i = 0; i < connections; i++) {
        try (Socket refused = new Socket("127.0.0.1", rig.port())) {
          refused.setSoTimeout(10_000);
          assertThat(SignerRig.drain(refused)).isEmpty();
        }
      }

      // Pausa de 20 ms entre uma falha e a aceitação seguinte.
      assertThat(Duration.ofNanos(System.nanoTime() - start))
          .isGreaterThanOrEqualTo(Duration.ofMillis(20L * (connections - 1)));
      assertThat(failures).hasValue(0);
      assertSigned(rig, seal);
      assertThat(counter.sum()).isEqualTo(before + connections);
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
      Process broken = signer.launch("broken", AcceptLoopBreaker.class.getName(), testClasses());

      assertThat(broken.waitFor(30, TimeUnit.SECONDS)).isTrue();
      assertThat(signer.output("broken"))
          .containsSubsequence(
              "event=signer_ready", "event=accept_loop_ended", "event=signer_stopped");
      assertThat(broken.exitValue()).isEqualTo(1);
    }
  }

  private static String testClasses() throws Exception {
    return Path.of(
            SignerAcceptLoopIT.class.getProtectionDomain().getCodeSource().getLocation().toURI())
        .toString();
  }

  /** A JVM não tenta de novo a carga que falhou: só outro processo volta a atender. */
  @Test
  void theProcessExitsWithAFailureWhenAClassIsLost(@TempDir Path materialDirectory)
      throws Exception {
    try (SignerProcess signer = new SignerProcess(temp, materialDirectory)) {
      Process broken = signer.launch("broken", LostClassBreaker.class.getName(), testClasses());
      int port = signer.awaitPort(broken, "broken");
      signer.awaitOutput("broken", LostClassBreaker.READY);

      SSLContext seal = SignerRig.clientContext(signer.rig.sealClient());
      assertThat(SignerRig.exchange(port, seal, signer.rig.message())).hasSizeLessThan(2);

      assertThat(broken.waitFor(30, TimeUnit.SECONDS)).isTrue();
      assertThat(signer.output("broken"))
          .containsSubsequence(
              "event=signer_ready", "event=class_loading_failed", "event=signer_stopped")
          .doesNotContain("nome-que-nao-aparece");
      assertThat(broken.exitValue()).isEqualTo(1);
    }
  }

  /**
   * Depois da subida, atender, recusar e avisar que falhou não carregam mais nenhuma classe do
   * módulo. Se a do aviso se perdesse, o processo ficaria no ar sem atender e sem sair.
   */
  @Test
  void theServiceLoadsNoClassOfTheModuleAfterTheStart(@TempDir Path materialDirectory)
      throws Exception {
    try (SignerProcess signer = new SignerProcess(temp, materialDirectory)) {
      Path loaded = temp.resolve("classes.log");
      signer.jvmOptions.add("-Xlog:class+load:file=" + loaded);
      Process running = signer.launch("loading", SignerProcess.MAIN);
      int port = signer.awaitPort(running, "loading");
      Set<String> atTheStart = moduleClasses(loaded);

      SSLContext seal = SignerRig.clientContext(signer.rig.sealClient());
      byte[] response = SignerRig.exchange(port, seal, signer.rig.message());
      assertThat(SignResponseCodec.decode(response).result()).isEqualTo(SignResult.SIGNED);
      byte[] malformed = signer.rig.message();
      malformed[0] = 9;
      SignerRig.exchange(port, seal, malformed);
      tryExchange(port, SignerRig.clientContext(null), signer.rig.message());
      signer.awaitOutput("loading", "reason=MALFORMED_REQUEST");
      signer.awaitOutput("loading", "reason=TLS_REFUSED");

      assertThat(atTheStart)
          .contains(LostClass.class.getName(), SealSignerServer.Failure.class.getName());
      assertThat(moduleClasses(loaded)).isEqualTo(atTheStart);
    }
  }

  private static Set<String> moduleClasses(Path log) throws IOException {
    return Pattern.compile("(io\\.github\\.okeimind\\.\\S+) source: file:")
        .matcher(Files.readString(log))
        .results()
        .map(match -> match.group(1))
        .collect(Collectors.toCollection(TreeSet::new));
  }

  /**
   * Conexões mudas tomam os descritores antes do primeiro pedido. Uma classe do fim do handshake
   * que só fosse carregada aí se perderia, e o processo ficaria no ar sem atender.
   */
  @Test
  void aShortageOfDescriptorsBeforeTheFirstRequestPasses(@TempDir Path materialDirectory)
      throws Exception {
    List<Socket> mute = new ArrayList<>();
    try (SignerProcess signer = new SignerProcess(temp, materialDirectory)) {
      signer.descriptors = DESCRIPTORS;
      signer.rig.properties.put("okei.signer.max-handshakes-per-seal-address", "32");
      signer.rig.properties.put("okei.signer.reserved-handshakes", "32");
      signer.rig.properties.put("okei.signer.max-handshakes", "64");
      signer.rig.properties.put("okei.signer.handshake-timeout-ms", "5000");
      Process running = signer.launch("short", SignerProcess.MAIN);
      int port = signer.awaitPort(running, "short");
      SSLContext seal = SignerRig.clientContext(signer.rig.sealClient());
      for (int i = 0; i < DESCRIPTORS + 8; i++) {
        mute.add(new Socket("127.0.0.1", port));
      }
      // Prova de que faltou descritor: a conexão que o processo não consegue aceitar é contada.
      signer.awaitOutput("short", "reason=NOT_ATTENDED");
      tryExchange(port, seal, signer.rig.message());
      for (Socket socket : mute) {
        socket.setSoLinger(true, 0);
        socket.close();
      }

      byte[] response = new byte[0];
      long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (response.length < 2 && System.nanoTime() < end) {
        Thread.sleep(200);
        response = tryExchange(port, seal, signer.rig.message());
      }
      assertThat(running.isAlive()).isTrue();
      assertThat(response).as(signer.output("short")).hasSizeGreaterThan(1);
      assertThat(SignResponseCodec.decode(response).result()).isEqualTo(SignResult.SIGNED);
    }
  }

  private static byte[] tryExchange(int port, SSLContext seal, byte[] message) {
    try {
      return SignerRig.exchange(port, seal, message);
    } catch (IOException e) {
      return new byte[0];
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
