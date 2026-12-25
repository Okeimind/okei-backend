package io.github.okeimind.shared.adapters.worm;

import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.S3WormProperties.Settings;
import io.github.okeimind.shared.adapters.worm.S3WormProperties.WriteMode;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * O {@link S3WormAdapter} sobre o {@link SimulatedS3}, com um bucket em modo compliance por
 * ambiente e a credencial gerada a cada execução. Ao fechar, confere que nenhuma requisição saiu
 * das cinco operações permitidas ({@link WormOperations}).
 */
public final class SimulatedWorm implements AutoCloseable {

  /** Retenção padrão dos buckets, pouco acima de dez anos. */
  public static final int RETENTION_DAYS = 3653;

  public final SimulatedS3 server;
  public final String production = "worm-production-" + randomHex(4);
  public final String sandbox = "worm-sandbox-" + randomHex(4);
  public final String accessKey;
  public final String secretKey;
  private final List<S3WormClients> clients = new ArrayList<>();

  /** Prazo de leitura e tentativas dos adaptadores criados depois de mudar. */
  public Duration readTimeout = Duration.ofSeconds(10);

  int readAttempts = 3;

  private SimulatedWorm(Clock clock, String accessKey, String secretKey) {
    this.accessKey = accessKey;
    this.secretKey = secretKey;
    this.server = SimulatedS3.start(clock);
    server.lockedBucket(production, "COMPLIANCE", RETENTION_DAYS);
    server.lockedBucket(sandbox, "COMPLIANCE", RETENTION_DAYS);
  }

  public static SimulatedWorm start(Clock clock) {
    return start(clock, "test" + randomHex(8), randomHex(20));
  }

  public static SimulatedWorm start(Clock clock, String accessKey, String secretKey) {
    return new SimulatedWorm(clock, accessKey, secretKey);
  }

  /** Como o provedor trata a gravação numa chave que já existe. */
  public enum Provider {
    /** Atende a condição. */
    CONDITIONAL,
    /** Não atende a condição, e o adaptador não a manda. */
    UNCONDITIONAL,
    /** Aceita a condição, não a cumpre e não avisa. */
    IGNORES_THE_CONDITION
  }

  public WormPort port(Provider provider) {
    if (provider == Provider.IGNORES_THE_CONDITION) {
      server.ignoringTheWriteCondition();
    }
    return provider == Provider.UNCONDITIONAL ? unconditional() : conditional();
  }

  public WormPort conditional() {
    return adapter(WriteMode.CONDITIONAL, buckets());
  }

  public WormPort unconditional() {
    return adapter(WriteMode.UNCONDITIONAL, buckets());
  }

  Map<String, String> buckets() {
    Map<String, String> buckets = new LinkedHashMap<>();
    buckets.put("production", production);
    buckets.put("sandbox", sandbox);
    return buckets;
  }

  S3WormAdapter adapter(WriteMode mode, Map<String, String> buckets) {
    return new S3WormAdapter(clients(mode, buckets), buckets, mode);
  }

  S3WormClients clients(WriteMode mode, Map<String, String> buckets) {
    S3WormClients created =
        new S3WormClients(settings(server.endpoint(), accessKey, secretKey, mode, buckets));
    clients.add(created);
    return created;
  }

  private Settings settings(
      URI endpoint,
      String accessKey,
      String secretKey,
      WriteMode mode,
      Map<String, String> buckets) {
    return new Settings(
        endpoint,
        SimulatedS3.REGION,
        accessKey,
        secretKey,
        mode,
        true,
        Duration.ofSeconds(2),
        readTimeout,
        readAttempts,
        buckets);
  }

  /** As propriedades do provedor apontadas para o servidor simulado, no modo condicional. */
  public String[] properties() {
    return new String[] {
      "okei.worm.provider.endpoint=" + server.endpoint(),
      "okei.worm.provider.region=" + SimulatedS3.REGION,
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
    server.close();
    WormOperations.assertOnlyAllowed(server.history());
  }

  static String randomHex(int bytes) {
    byte[] random = new byte[bytes];
    new SecureRandom().nextBytes(random);
    return HexFormat.of().formatHex(random);
  }
}
