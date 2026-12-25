package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Conexões mudas de endereços que não são do {@code seal} não o deixam sem atendimento. O endereço
 * de origem é o que o teste atribui a cada conexão ({@link SourceAddresses}).
 */
class SignerHandshakeBudgetIT {

  private static final String SEAL = "10.20.0.7";
  private static final Duration ATTACK = Duration.ofSeconds(60);
  private static final int ATTACKERS = 10;

  /** O padrão por endereço, por literal. */
  private static final int PER_ADDRESS = 4;

  /** O padrão por endereço dos blocos do {@code seal}, por literal. */
  private static final int PER_SEAL_ADDRESS = 8;

  /** Prazo de um pedido do {@code seal}, do connect à resposta. */
  private static final Duration DEADLINE = Duration.ofSeconds(5);

  @TempDir Path temp;
  private final SourceAddresses sources = new SourceAddresses();
  private final List<Socket> opened = new ArrayList<>();
  private SignerRig rig;
  private SSLContext seal;

  @BeforeEach
  void prepare() {
    rig = new SignerRig(SealEnvironment.PRODUCTION, temp);
    rig.properties.put("okei.signer.seal-networks", "10.20.0.0/24");
    rig.connector =
        real -> new SealSignerServer.Connector(real.threads(), sources, real.listeners());
    seal = SignerRig.clientContext(rig.sealClient());
  }

  @AfterEach
  void stop() throws IOException {
    for (Socket socket : opened) {
      socket.close();
    }
    rig.close();
  }

  private static String attacker(int index) {
    return "192.0.2." + (index + 1);
  }

  private Socket mute(String source) throws IOException {
    Socket socket = sources.connect(source, rig.port());
    opened.add(socket);
    return socket;
  }

  private boolean signed(String source) throws IOException {
    byte[] response = sources.exchange(source, rig.port(), seal, rig.message());
    return response.length > 0 && SignResponseCodec.decode(response).result() == SignResult.SIGNED;
  }

  @Test
  void theSealIsServedDuringAContinuousAttackFromTenAddresses() throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    int served = 0;
    int total = 0;
    try (LogCapture capture = new LogCapture()) {
      rig.start();
      long end = System.nanoTime() + ATTACK.toNanos();
      ExecutorService attack = Executors.newFixedThreadPool(ATTACKERS * PER_ADDRESS);
      try {
        for (int i = 0; i < ATTACKERS * PER_ADDRESS; i++) {
          String source = attacker(i % ATTACKERS);
          attack.execute(() -> hold(source, end, attempts));
        }
        Thread.sleep(500);
        while (System.nanoTime() < end) {
          total++;
          long start = System.nanoTime();
          try {
            if (signed(SEAL) && System.nanoTime() - start < DEADLINE.toNanos()) {
              served++;
            }
          } catch (IOException e) {
            // Conta como pedido não atendido.
          }
        }
      } finally {
        attack.shutdown();
        assertThat(attack.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
      }
      System.out.printf(
          "ATAQUE: %d de %d pedidos do seal atendidos; %d conexões mudas%n",
          served, total, attempts.get());

      assertThat(total).isGreaterThan(100);
      assertThat(served / (double) total).as(served + " of " + total).isGreaterThanOrEqualTo(0.99);
      // O ataque encheu as vagas de fora da reserva o tempo todo.
      assertThat(attempts.get()).isGreaterThan(ATTACKERS * PER_ADDRESS * 10);
      for (HandshakeRefusal reason : HandshakeRefusal.values()) {
        assertThat(capture.lines.stream().filter(line -> line.contains("reason=" + reason)))
            .as("lines with " + reason)
            .hasSizeLessThanOrEqualTo(2);
      }
      assertThat(capture.lines)
          .anyMatch(line -> line.contains("reason=HANDSHAKE_LIMIT"))
          .noneMatch(line ->
              line.contains("192.0.2") || line.contains("10.20.0") || line.contains("127.0.0"));
    }
  }

  /** Abre conexões mudas em sequência: cada uma dura até o servidor derrubá-la. */
  private void hold(String source, long end, AtomicInteger attempts) {
    while (System.nanoTime() < end) {
      try (Socket socket = sources.connect(source, rig.port())) {
        attempts.incrementAndGet();
        SignerRig.drain(socket);
        Thread.sleep(5);
      } catch (IOException e) {
        // Recusada: tenta de novo.
      } catch (InterruptedException e) {
        return;
      }
    }
  }

  /** Vagas comuns cheias: outra origem fica de fora, e o {@code seal} entra pela reserva. */
  @Test
  void theReservedHandshakesAreOnlyForTheSeal() throws Exception {
    rig.properties.put("okei.signer.handshake-timeout-ms", "15000");
    rig.start();
    try (LogCapture capture = new LogCapture()) {
      // Tantas quantas as vagas no total, das quais 8 são reservadas.
      for (int i = 0; i < 32; i++) {
        mute(attacker(i % 8));
      }
      capture.await("reason=HANDSHAKE_LIMIT");
    }

    assertThat(signedInParallel(3)).isEqualTo(3 * PER_SEAL_ADDRESS);
  }

  /** Oito pedidos ao mesmo tempo de um endereço só, repetidos: nenhum é recusado. */
  @Test
  void eightParallelRequestsOfOneSealAddressAreAllServed() throws Exception {
    // O que está em prova é a vaga, e não a velocidade da máquina que roda o teste.
    rig.properties.put("okei.signer.handshake-timeout-ms", "15000");
    rig.start();

    assertThat(signedInParallel(40)).isEqualTo(40 * PER_SEAL_ADDRESS);
  }

  /** Quantos foram atendidos, com cada um dos oito clientes mandando {@code times} em sequência. */
  private int signedInParallel(int times) throws Exception {
    AtomicInteger served = new AtomicInteger();
    CyclicBarrier together = new CyclicBarrier(PER_SEAL_ADDRESS);
    ExecutorService clients = Executors.newFixedThreadPool(PER_SEAL_ADDRESS);
    try {
      List<Future<?>> running = new ArrayList<>();
      for (int i = 0; i < PER_SEAL_ADDRESS; i++) {
        running.add(
            clients.submit(() -> {
              for (int n = 0; n < times; n++) {
                together.await(60, TimeUnit.SECONDS);
                try {
                  if (signed(SEAL)) {
                    served.incrementAndGet();
                  }
                } catch (IOException e) {
                  // Conta como pedido não atendido.
                }
              }
              return null;
            }));
      }
      for (Future<?> client : running) {
        client.get(120, TimeUnit.SECONDS);
      }
    } finally {
      clients.shutdownNow();
    }
    return served.get();
  }

  @Test
  void oneAddressOfTheSealHoldsAtMostEightHandshakes() throws Exception {
    rig.properties.put("okei.signer.handshake-timeout-ms", "15000");
    rig.start();
    for (int i = 0; i < PER_SEAL_ADDRESS; i++) {
      mute(SEAL);
    }

    try (LogCapture capture = new LogCapture()) {
      assertThat(SignerRig.drain(mute(SEAL))).isEmpty();
      capture.await("reason=ADDRESS_LIMIT");
    }
    assertThat(signed("10.20.0.8")).isTrue();
  }

  @Test
  void oneAddressHoldsAtMostFourHandshakes() throws Exception {
    rig.properties.put("okei.signer.handshake-timeout-ms", "15000");
    rig.start();
    for (int i = 0; i < PER_ADDRESS; i++) {
      mute(attacker(0));
    }

    try (LogCapture capture = new LogCapture()) {
      assertThat(SignerRig.drain(mute(attacker(0)))).isEmpty();
      capture.await("reason=ADDRESS_LIMIT");
    }
    // O limite é de cada endereço, e o SAN continua sendo o que decide quem é atendido.
    assertThat(signed(attacker(1))).isTrue();
  }

  /** Trocar de endereço dentro do /64 não dá mais vagas. */
  @Test
  void anIpv6NetworkHoldsAtMostFourHandshakes() throws Exception {
    rig.properties.put("okei.signer.handshake-timeout-ms", "15000");
    rig.start();
    for (int i = 0; i < PER_ADDRESS; i++) {
      mute("2001:db8::" + (i + 1));
    }

    try (LogCapture capture = new LogCapture()) {
      assertThat(SignerRig.drain(mute("2001:db8::9"))).isEmpty();
      capture.await("reason=ADDRESS_LIMIT");
    }
    assertThat(signed("2001:db8:0:1::1")).isTrue();
  }

  /** Sem endereço fictício: conta o que o sistema informa. */
  @Test
  void theLimitUsesTheAddressOfTheConnection() throws Exception {
    rig.connector = real -> real;
    rig.properties.put("okei.signer.handshake-timeout-ms", "15000");
    rig.start();
    for (int i = 0; i < PER_ADDRESS; i++) {
      opened.add(new Socket("127.0.0.1", rig.port()));
    }

    try (LogCapture capture = new LogCapture();
        Socket refused = new Socket("127.0.0.1", rig.port())) {
      refused.setSoTimeout(10_000);
      assertThat(SignerRig.drain(refused)).isEmpty();
      capture.await("reason=ADDRESS_LIMIT");
    }
  }

  /** A única vaga de pedido continua livre com handshakes abertos. */
  @Test
  void aConnectionTakesARequestSlotOnlyAfterTheCertificateIsAccepted() throws Exception {
    rig.properties.put("okei.signer.max-connections", "1");
    rig.properties.put("okei.signer.handshake-timeout-ms", "15000");
    rig.start();
    for (int i = 0; i < 3; i++) {
      mute(attacker(i));
    }

    assertThat(signed(SEAL)).isTrue();
  }

  /** Seis pedidos em curso do mesmo endereço, que só pode ter quatro handshakes ao mesmo tempo. */
  @Test
  void anAcceptedConnectionGivesItsHandshakeBack() throws Exception {
    rig.properties.put("okei.signer.read-timeout-ms", "20000");
    rig.properties.put("okei.signer.handshake-timeout-ms", "15000");
    rig.start();
    List<SSLSocket> accepted = new ArrayList<>();
    for (int i = 0; i < PER_ADDRESS + 2; i++) {
      // No TLS 1.2 o servidor é o último a falar: quando o cliente termina, ele já foi aceito.
      SSLSocket socket = sources.connect(attacker(0), rig.port(), seal, "TLSv1.2");
      opened.add(socket);
      socket.startHandshake();
      accepted.add(socket);
    }

    for (SSLSocket socket : accepted) {
      socket.getOutputStream().write(rig.message());
      socket.getOutputStream().flush();
      assertThat(SignResponseCodec.decode(SignerRig.drain(socket)).result())
          .isEqualTo(SignResult.SIGNED);
    }
  }

  /** Um ClientHello de verdade, um byte por vez: cada leitura anda, e o prazo não se renova. */
  @Test
  void aDrippedHandshakeDoesNotOutliveTheDeadline() throws Exception {
    rig.properties.put("okei.signer.handshake-timeout-ms", "1000");
    rig.start();
    SSLEngine engine = seal.createSSLEngine();
    engine.setUseClientMode(true);
    ByteBuffer hello = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
    engine.wrap(ByteBuffer.allocate(0), hello);
    hello.flip();

    try (LogCapture capture = new LogCapture()) {
      Socket dripping = mute(attacker(0));
      try {
        while (hello.hasRemaining()) {
          dripping.getOutputStream().write(hello.get());
          Thread.sleep(50);
        }
      } catch (IOException e) {
        // Derrubada no prazo.
      }
      assertThat(hello.remaining()).isPositive();
      capture.await("reason=HANDSHAKE_TIMEOUT");
    }
  }

  @Test
  void theHandshakeHasItsOwnDeadline() throws Exception {
    rig.properties.put("okei.signer.handshake-timeout-ms", "500");
    rig.properties.put("okei.signer.read-timeout-ms", "60000");
    rig.start();

    try (LogCapture capture = new LogCapture()) {
      assertThat(SignerRig.drain(mute(attacker(0)))).hasSizeLessThan(64);
      capture.await("reason=HANDSHAKE_TIMEOUT");
    }
  }
}
