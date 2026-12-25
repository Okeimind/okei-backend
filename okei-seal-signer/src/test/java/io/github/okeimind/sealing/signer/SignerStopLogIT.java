package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.sealing.protocol.SignRequest;
import io.github.okeimind.sealing.protocol.SignRequestCodec;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Como o {@code SealSignerMain} termina, visto de fora: sinais, código de saída e log. */
class SignerStopLogIT {

  /** Código com que a JVM sai por SIGTERM. */
  private static final int TERMINATED = 143;

  /** Posição do último byte do pedido. */
  private static final int LAST = SignRequestCodec.LENGTH - 1;

  @TempDir Path reachable;
  @TempDir Path materialDirectory;
  private SignerProcess signer;

  @BeforeEach
  void prepare() throws IOException {
    signer = new SignerProcess(reachable, materialDirectory);
    signer.rig.properties.put("okei.signer.read-timeout-ms", "4000");
  }

  @AfterEach
  void stop() throws InterruptedException {
    signer.close();
  }

  @Test
  void sigtermIsTheLastLineOfTheLog() throws Exception {
    Process running = signer.launch("service", SignerProcess.MAIN);
    signer.awaitPort(running, "service");

    running.destroy();

    assertThat(running.waitFor(20, TimeUnit.SECONDS)).isTrue();
    assertThat(running.exitValue()).isEqualTo(TERMINATED);
    assertThat(signer.output("service").strip())
        .endsWith("event=signer_stopped environment=production");
  }

  /** Os pedidos terminam de chegar depois do SIGTERM, com a porta já fechada. */
  @Test
  void eachSignatureIssuedWhileStoppingIsInTheLog() throws Exception {
    Process running = signer.launch("service", SignerProcess.MAIN);
    int port = signer.awaitPort(running, "service");
    SSLContext seal = SignerRig.clientContext(signer.rig.sealClient());
    Map<SignRequest, SSLSocket> pending = new LinkedHashMap<>();
    for (int i = 0; i < 3; i++) {
      SignRequest request = signer.rig.request();
      SSLSocket socket = SignerRig.connect(port, seal);
      pending.put(request, socket);
      socket.getOutputStream().write(SignRequestCodec.encode(request), 0, LAST);
      socket.getOutputStream().flush();
    }

    running.destroy();
    awaitClosedPort(port);

    List<String> expected = new ArrayList<>();
    for (Map.Entry<SignRequest, SSLSocket> entry : pending.entrySet()) {
      try (SSLSocket socket = entry.getValue()) {
        socket.getOutputStream().write(SignRequestCodec.encode(entry.getKey()), LAST, 1);
        socket.getOutputStream().flush();
        assertThat(SignResponseCodec.decode(SignerRig.drain(socket)).result())
            .isEqualTo(SignResult.SIGNED);
      }
      expected.add("event=signature_issued");
      expected.add("document_id=" + entry.getKey().documentId());
    }
    expected.add("event=signer_stopped");
    assertThat(running.waitFor(20, TimeUnit.SECONDS)).isTrue();
    assertThat(signer.output("service")).containsSubsequence(expected);
  }

  private static void awaitClosedPort(int port) throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < end) {
      try (Socket probe = new Socket("127.0.0.1", port)) {
        Thread.sleep(20);
      } catch (IOException e) {
        return;
      }
    }
    throw new AssertionError("the port is still open");
  }
}
