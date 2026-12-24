package io.github.okeimind.shared.adapters.worm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.WormBucketLock;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormException;
import io.github.okeimind.shared.WormLockMode;
import io.github.okeimind.shared.WormObjectExistsException;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.WormRetention;
import io.github.okeimind.shared.adapters.worm.S3WormProperties.WriteMode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * O {@link S3WormAdapter} contra o SeaweedFS do Compose, que atende as nove operações da {@link
 * ObjectLockProbe}: o contrato da porta, os dois modos de escrita, a listagem além da página, o
 * marcador de exclusão e as duas consultas. As falhas e os desvios do provedor ficam no {@link
 * S3WormAdapterTest}, sobre o servidor simulado.
 */
class S3WormAdapterIT {

  private static final byte[] FIRST = "primeiro".getBytes(StandardCharsets.UTF_8);
  private static final byte[] SECOND = "segundo".getBytes(StandardCharsets.UTF_8);
  private static final int DAYS = 3653;

  private static SeaweedFs seaweed;

  @BeforeAll
  static void start() {
    seaweed = SeaweedFs.start();
  }

  @AfterAll
  static void stop() {
    if (seaweed != null) {
      seaweed.close();
    }
  }

  private static S3Client admin() {
    return seaweed.administration();
  }

  private static Map<String, String> buckets(String... environments) {
    Map<String, String> buckets = new LinkedHashMap<>();
    for (String environment : environments) {
      buckets.put(environment, seaweed.lockedBucket("COMPLIANCE", DAYS));
    }
    return buckets;
  }

  private static S3WormAdapter adapter(WriteMode mode, Map<String, String> buckets) {
    return new S3WormAdapter(seaweed.clients(mode, buckets), buckets, mode);
  }

  private static void write(String bucket, String key, byte[] content) {
    admin()
        .putObject(
            request -> request.bucket(bucket).key(key).contentMD5(SimulatedS3.md5(content)),
            RequestBody.fromBytes(content));
  }

  /** O contrato da porta, com um bucket para cada ambiente das chaves dele. */
  @Nested
  class PortContract extends WormPortContractTest.Contract {

    private final WormPort worm =
        adapter(WriteMode.CONDITIONAL, buckets("production", "sandbox", "test"));

    @Override
    WormPort worm() {
      return worm;
    }
  }

  @ParameterizedTest
  @EnumSource(WriteMode.class)
  void theSecondWriteIsNeverASuccess(WriteMode mode) {
    WormPort worm = adapter(mode, buckets("production", "sandbox"));
    String key = "checkpoints/production/1";
    String version = worm.putIfAbsent(key, FIRST);

    assertThatThrownBy(() -> worm.putIfAbsent(key, SECOND))
        .isInstanceOf(WormObjectExistsException.class);

    assertThat(worm.versions(key))
        .hasSize(mode == WriteMode.CONDITIONAL ? 1 : 2)
        .first()
        .isEqualTo(version);
    assertThat(worm.read(key, version)).hasValue(FIRST);
  }

  @Test
  void versionsComeFromTheOldestToTheNewestAndOnlyOfTheExactKey() {
    Map<String, String> buckets = buckets("production", "sandbox");
    WormPort worm = adapter(WriteMode.CONDITIONAL, buckets);
    for (String key : List.of("checkpoints/production/1", "checkpoints/production/10")) {
      for (int i = 0; i < 4; i++) {
        write(buckets.get("production"), key, new byte[] {(byte) i});
      }
    }

    List<String> versions = worm.versions("checkpoints/production/1");

    assertThat(versions).hasSize(4);
    for (int i = 0; i < 4; i++) {
      assertThat(worm.read("checkpoints/production/1", versions.get(i)))
          .hasValue(new byte[] {(byte) i});
    }
  }

  @Test
  void aDeleteMarkerHidesNothing() {
    Map<String, String> buckets = buckets("production", "sandbox");
    WormPort worm = adapter(WriteMode.CONDITIONAL, buckets);
    String key = "checkpoints/production/1";
    String version = worm.putIfAbsent(key, FIRST);
    String marker =
        admin()
            .deleteObject(request -> request.bucket(buckets.get("production")).key(key))
            .versionId();

    assertThat(worm.list("checkpoints/production/")).containsExactly(key);
    assertThat(worm.versions(key)).containsExactly(version);
    assertThat(worm.read(key, version)).hasValue(FIRST);
    assertThat(marker).isNotBlank();
    assertThat(worm.read(key, marker)).isEmpty();
  }

  @Test
  void everyKeyIsListedPastThePageOfTheServer() throws Exception {
    Map<String, String> buckets = buckets("production", "sandbox");
    List<String> written = new ArrayList<>();
    try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
      List<Future<?>> writes = new ArrayList<>();
      for (int i = 1; i <= 2500; i++) {
        String key = "checkpoints/production/" + String.format("%020d", i);
        written.add(key);
        writes.add(pool.submit(() -> write(buckets.get("production"), key, FIRST)));
      }
      for (Future<?> write : writes) {
        write.get();
      }
    }
    WormPort worm = adapter(WriteMode.CONDITIONAL, buckets);

    assertThat(worm.list("checkpoints/production/")).isEqualTo(written);
    worm.putIfAbsent("checkpoints/sandbox/1", FIRST);
    assertThat(worm.list("checkpoints/")).hasSize(2501).last().isEqualTo("checkpoints/sandbox/1");
    write(buckets.get("production"), "checkpoints/sandbox/7", FIRST);
    assertThat(worm.list("")).hasSize(2501).doesNotContain("checkpoints/sandbox/7");
  }

  @Test
  void theTwoQueriesReportWhatTheServerStores() {
    Map<String, String> buckets = new LinkedHashMap<>();
    buckets.put("production", seaweed.lockedBucket("COMPLIANCE", DAYS));
    buckets.put("sandbox", seaweed.lockedBucket("GOVERNANCE", 40));
    WormPort worm = adapter(WriteMode.CONDITIONAL, buckets);

    assertThat(worm.bucketLock(WormEnvironment.PRODUCTION))
        .isEqualTo(new WormBucketLock(WormLockMode.COMPLIANCE, Duration.ofDays(DAYS)));
    assertThat(worm.bucketLock(WormEnvironment.SANDBOX))
        .isEqualTo(new WormBucketLock(WormLockMode.GOVERNANCE, Duration.ofDays(40)));
    String key = "checkpoints/production/1";
    WormRetention production = worm.retention(key, worm.putIfAbsent(key, FIRST)).orElseThrow();
    assertThat(production.mode()).isEqualTo(WormLockMode.COMPLIANCE);
    assertThat(production.retainUntil()).isNotNull();
    String other = "checkpoints/sandbox/1";
    assertThat(worm.retention(other, worm.putIfAbsent(other, FIRST)).orElseThrow().mode())
        .isEqualTo(WormLockMode.GOVERNANCE);
    assertThat(worm.retention(key, "0".repeat(32))).isEmpty();
  }

  @Test
  void aBucketWithoutObjectLockIsReportedAsUnlocked() {
    Map<String, String> buckets = buckets("production");
    buckets.put("sandbox", seaweed.bucket(false));
    WormPort worm = adapter(WriteMode.CONDITIONAL, buckets);

    assertThat(worm.bucketLock(WormEnvironment.SANDBOX))
        .isEqualTo(new WormBucketLock(WormLockMode.NONE, null));
  }

  @Test
  void aRefusedCredentialIsAFailure() {
    Map<String, String> buckets = buckets("production", "sandbox");
    WormPort worm =
        new S3WormAdapter(
            seaweed.clients("not-the-secret", WriteMode.CONDITIONAL, buckets),
            buckets,
            WriteMode.CONDITIONAL);

    assertThatThrownBy(() -> worm.putIfAbsent("checkpoints/production/1", FIRST))
        .isExactlyInstanceOf(WormException.class);
    assertThatThrownBy(() -> worm.bucketLock(WormEnvironment.PRODUCTION))
        .isExactlyInstanceOf(WormException.class);
    assertThatThrownBy(() -> worm.list("checkpoints/")).isExactlyInstanceOf(WormException.class);
  }
}
