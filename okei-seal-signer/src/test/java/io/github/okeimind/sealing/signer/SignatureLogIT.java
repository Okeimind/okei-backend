package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignRequest;
import io.github.okeimind.sealing.protocol.SignRequestCodec;
import io.github.okeimind.sealing.protocol.SignResponse;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import io.github.okeimind.sealing.signer.adapters.log.LocalSignatureLogAdapter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** O registro de cada pedido: antes da assinatura, um objeto por pedido, com estes campos. */
class SignatureLogIT {

  private static final Duration CAP = Duration.ofSeconds(15);

  @TempDir Path temp;
  private SignerRig rig;
  private SSLContext seal;
  private TimeZone zone;

  @BeforeEach
  void start() {
    zone = TimeZone.getDefault();
    // Treze horas à frente de UTC: uma data em hora local cai no dia seguinte.
    TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Tongatapu"));
    rig = new SignerRig(SealEnvironment.PRODUCTION, temp);
    rig.properties.put("okei.signer.log-timeout-ms", "700");
    rig.start();
    seal = SignerRig.clientContext(rig.sealClient());
  }

  @AfterEach
  void stop() {
    rig.close();
    TimeZone.setDefault(zone);
  }

  private SignResult send(SignRequest request) {
    return assertTimeoutPreemptively(
            CAP,
            () ->
                SignResponseCodec.decode(
                    SignerRig.exchange(rig.port(), seal, SignRequestCodec.encode(request))))
        .result();
  }

  private String certificateSha256() throws Exception {
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256").digest(rig.material.certificate().getEncoded()));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "2026-12-24T12:00:00Z, 2026-12-24",
    "2026-12-24T12:00:00.500Z, 2026-12-24",
    "2026-12-24T12:00:00.123456Z, 2026-12-24",
    "2026-12-24T23:59:59.999999Z, 2026-12-24",
    "2026-12-25T00:00:00Z, 2026-12-25",
    "2027-01-01T00:00:00.000001Z, 2027-01-01"
  })
  void objectHasTheKeyAndTheContentOfTheRequest(Instant now, String day) throws Exception {
    rig.clock.set(now);
    SignRequest request = rig.request();

    assertThat(send(request)).isEqualTo(SignResult.SIGNED);

    assertThat(rig.log.objects).hasSize(1);
    Map.Entry<String, byte[]> object = rig.log.objects.entrySet().iterator().next();
    String prefix = "signer/production/" + day + "/";
    assertThat(object.getKey()).startsWith(prefix);
    String id = object.getKey().substring(prefix.length());
    UUID requestId = UUID.fromString(id);
    assertThat(requestId.version()).isEqualTo(7);
    assertThat(requestId.variant()).isEqualTo(2);
    assertThat(requestId.getMostSignificantBits() >>> 16).isEqualTo(now.toEpochMilli());
    assertThat(new String(object.getValue(), StandardCharsets.UTF_8))
        .isEqualTo(
            "{\"algorithm\":\"RSA_PKCS1_SHA256\",\"certificate_serial\":\""
                + rig.material.issued().serial()
                + "\",\"certificate_sha256\":\""
                + certificateSha256()
                + "\",\"digest\":\""
                + HexFormat.of().formatHex(SignerRig.digest())
                + "\",\"document_id\":\""
                + request.documentId()
                + "\",\"environment\":\"production\",\"job_id\":\""
                + request.jobId()
                + "\",\"received_at\":\""
                + now
                + "\",\"request_id\":\""
                + id
                + "\",\"version\":\"1\"}");
  }

  @Test
  void theObjectIsWrittenBeforeTheSignature() {
    List<String> order = new CopyOnWriteArrayList<>();
    rig.log.onWrite = () -> order.add("log");
    rig.onSign = thread -> order.add("sign");

    assertThat(send(rig.request())).isEqualTo(SignResult.SIGNED);

    assertThat(order).containsExactly("log", "sign");
  }

  @Test
  void aFailedWriteMeansNoSignature() {
    rig.log.failing = true;

    assertThat(send(rig.request())).isEqualTo(SignResult.UNAVAILABLE);

    assertThat(rig.signings).hasValue(0);
    assertThat(rig.log.objects).isEmpty();
    rig.log.failing = false;
    assertThat(send(rig.request())).isEqualTo(SignResult.SIGNED);
  }

  @Test
  void aWriteThatDoesNotFinishInTimeMeansNoSignature() {
    rig.log.hangUntil = new CountDownLatch(1);

    assertThat(send(rig.request())).isEqualTo(SignResult.UNAVAILABLE);

    assertThat(rig.signings).hasValue(0);
    rig.log.hangUntil = null;
    assertThat(send(rig.request())).isEqualTo(SignResult.SIGNED);
  }

  /** O pedido já foi recusado: a gravação atrasada não pode criar o objeto depois. */
  @Test
  void aWriteThatIsLateIsCancelled() throws Exception {
    CountDownLatch storage = new CountDownLatch(1);
    rig.log.hangUntil = storage;

    assertThat(send(rig.request())).isEqualTo(SignResult.UNAVAILABLE);

    long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (rig.log.interrupted.get() == 0 && System.nanoTime() < end) {
      Thread.sleep(10);
    }
    assertThat(rig.log.interrupted).hasValue(1);
    storage.countDown();
    assertThat(send(rig.request())).isEqualTo(SignResult.SIGNED);
    assertThat(rig.log.objects).hasSize(1);
  }

  @Test
  void aRepeatedRequestLeavesTwoObjectsAndIsSigned() {
    SignRequest request = rig.request();

    assertThat(send(request)).isEqualTo(SignResult.SIGNED);
    assertThat(send(request)).isEqualTo(SignResult.SIGNED);

    assertThat(rig.log.objects).hasSize(2);
    assertThat(rig.signings).hasValue(2);
  }

  @Test
  void aSigningFailureLeavesTheObject() {
    rig.onSign =
        thread -> {
          throw new IllegalStateException();
        };

    assertThat(send(rig.request())).isEqualTo(SignResult.UNAVAILABLE);

    assertThat(rig.log.objects).hasSize(1);
  }

  @Test
  void theLocalAdapterRefusesTheSecondWriteAndKeepsTheFirst() throws IOException {
    Path root = temp.resolve("local-log");
    SignatureLogPort log = new LocalSignatureLogAdapter(root);
    String key = "signer/sandbox/2026-12-24/01941f29-7c00-7000-8000-00000000000c";
    byte[] first = "primeiro".getBytes(StandardCharsets.UTF_8);

    log.putNew(key, first);

    assertThatThrownBy(() -> log.putNew(key, new byte[] {1}))
        .isInstanceOf(SignatureLogException.class)
        .hasNoCause();
    assertThat(Files.readAllBytes(root.resolve(key))).isEqualTo(first);
    try (Stream<Path> files = Files.walk(root)) {
      assertThat(files.filter(Files::isRegularFile)).containsExactly(root.resolve(key));
    }
  }

  @ParameterizedTest
  @CsvSource({
    "../fora",
    "signer/production/2026-12-24/../../../fora",
    "checkpoints/production/2026-12-24/01941f29-7c00-7000-8000-00000000000c",
    "signer/other/2026-12-24/01941f29-7c00-7000-8000-00000000000c"
  })
  void theLocalAdapterWritesOnlyUnderItsPrefix(String key) {
    Path root = temp.resolve("local-log");

    assertThatThrownBy(() -> new LocalSignatureLogAdapter(root).putNew(key, new byte[] {1}))
        .isInstanceOf(SignatureLogException.class);
    assertThat(root).doesNotExist();
  }

  @Test
  void theResponseOfARefusalHasNoSignature() {
    assertThat(SignResponse.refused(SignResult.UNAVAILABLE).signature()).isEmpty();
  }
}
