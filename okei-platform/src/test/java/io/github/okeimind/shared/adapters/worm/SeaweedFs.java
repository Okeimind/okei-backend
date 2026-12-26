package io.github.okeimind.shared.adapters.worm;

import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.S3WormProperties.Settings;
import io.github.okeimind.shared.adapters.worm.S3WormProperties.WriteMode;
import io.github.okeimind.testing.ContainerStartup;
import io.github.okeimind.testing.LoopbackContainer;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ObjectLockEnabled;

/** SeaweedFS do Compose num contêiner do teste, com credencial gerada a cada execução. */
public final class SeaweedFs implements AutoCloseable {

  /** A mesma imagem do {@code compose.yaml}; o {@code ObjectLockProbeIT} confere. */
  static final String IMAGE = "chrislusf/seaweedfs:4.57";

  static final String REGION = "us-east-1";

  private static final int S3_PORT = 8333;

  final String accessKey = "test" + randomHex(8);
  final String secretKey = randomHex(24);
  private final GenericContainer<?> container;
  private final List<S3WormClients> clients = Collections.synchronizedList(new ArrayList<>());
  private S3Client administration;

  private SeaweedFs() {
    container =
        ContainerStartup.waitingFor(
            new LoopbackContainer(DockerImageName.parse(IMAGE))
                .withEnv("AWS_ACCESS_KEY_ID", accessKey)
                .withEnv("AWS_SECRET_ACCESS_KEY", secretKey)
                .withCommand(
                    "mini",
                    "-dir=/data",
                    "-master.telemetry=false",
                    "-admin.ui=false",
                    "-webdav=false",
                    "-mq.broker=false")
                .withExposedPorts(S3_PORT),
            Wait.forHttp("/healthz").forPort(S3_PORT).forStatusCode(200));
  }

  public static SeaweedFs start() {
    SeaweedFs seaweed = new SeaweedFs();
    seaweed.container.start();
    seaweed.administration = seaweed.clients(WriteMode.UNCONDITIONAL, Map.of()).reader();
    return seaweed;
  }

  URI endpoint() {
    return URI.create("http://" + container.getHost() + ":" + container.getMappedPort(S3_PORT));
  }

  S3WormClients clients(WriteMode mode, Map<String, String> buckets) {
    return clients(secretKey, mode, buckets);
  }

  S3WormClients clients(String secret, WriteMode mode, Map<String, String> buckets) {
    S3WormClients created =
        new S3WormClients(
            new Settings(
                endpoint(),
                REGION,
                accessKey,
                secret,
                mode,
                true,
                Duration.ofSeconds(5),
                Duration.ofSeconds(30),
                3,
                buckets));
    clients.add(created);
    return created;
  }

  /** Cliente da administração do teste: cria e configura buckets, o que o adaptador não faz. */
  S3Client administration() {
    return administration;
  }

  /** Bucket novo com versões, com ou sem Object Lock. */
  public String bucket(boolean objectLock) {
    String name = "worm-" + UUID.randomUUID();
    administration.createBucket(
        request -> request.bucket(name).objectLockEnabledForBucket(objectLock));
    if (!objectLock) {
      administration.putBucketVersioning(request ->
          request
              .bucket(name)
              .versioningConfiguration(
                  versioning -> versioning.status(BucketVersioningStatus.ENABLED)));
    }
    return name;
  }

  /** Bucket novo com a retenção padrão no modo ({@code COMPLIANCE} ou {@code GOVERNANCE}). */
  public String lockedBucket(String mode, int days) {
    String name = bucket(true);
    administration.putObjectLockConfiguration(request ->
        request
            .bucket(name)
            .objectLockConfiguration(lock ->
                lock.objectLockEnabled(ObjectLockEnabled.ENABLED)
                    .rule(rule ->
                        rule.defaultRetention(retention -> retention.mode(mode).days(days)))));
    return name;
  }

  /** O adaptador do provedor, no modo condicional, sobre os dois buckets. */
  public WormPort adapter(String production, String sandbox) {
    Map<String, String> buckets = Map.of("production", production, "sandbox", sandbox);
    return new S3WormAdapter(
        clients(WriteMode.CONDITIONAL, buckets), buckets, WriteMode.CONDITIONAL);
  }

  /** As propriedades do provedor apontadas para este servidor. */
  public String[] properties(String production, String sandbox) {
    return new String[] {
      "okei.worm.provider.endpoint=" + endpoint(),
      "okei.worm.provider.region=" + REGION,
      "okei.worm.provider.access-key=" + accessKey,
      "okei.worm.provider.secret-key=" + secretKey,
      "okei.worm.provider.path-style-access=true",
      "okei.worm.provider.production.bucket=" + production,
      "okei.worm.provider.sandbox.bucket=" + sandbox,
      "okei.worm.provider.write-mode=conditional"
    };
  }

  @Override
  public void close() {
    clients.forEach(S3WormClients::close);
    container.stop();
  }

  private static String randomHex(int bytes) {
    byte[] random = new byte[bytes];
    new SecureRandom().nextBytes(random);
    return HexFormat.of().formatHex(random);
  }
}
