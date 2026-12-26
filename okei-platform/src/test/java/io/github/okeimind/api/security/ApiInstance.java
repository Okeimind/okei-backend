package io.github.okeimind.api.security;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.internal.ratelimit.KeyCoalescer;
import io.github.okeimind.api.ratelimit.CredentialRateLimiter;
import io.github.okeimind.shared.MutableClock;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Uma instância do papel {@code api} vista pelos testes do limitador: o cliente HTTP dela, as
 * métricas, o relógio simulado e o coalescedor. {@link #start} sobe mais uma, no mesmo banco e com
 * a mesma chave do balde, como numa implantação com várias.
 */
final class ApiInstance implements AutoCloseable {

  /** Tempo de sobra para o que não depende do teste, mesmo com a máquina cheia. */
  private static final Duration AMPLE = Duration.ofSeconds(60);

  final ApiHttp http;
  final MutableClock clock;
  final KeyCoalescer coalescer;
  private final MeterRegistry meters;
  private final AutoCloseable resources;

  ApiInstance(int port, CredentialRateLimiter limiter, MeterRegistry meters, MutableClock clock) {
    this(port, limiter, meters, clock, () -> {});
  }

  private ApiInstance(
      int port,
      CredentialRateLimiter limiter,
      MeterRegistry meters,
      MutableClock clock,
      AutoCloseable resources) {
    this.http = new ApiHttp(port);
    this.meters = meters;
    this.clock = clock;
    this.resources = resources;
    Object buckets = ReflectionTestUtils.getField(limiter, "buckets");
    Object store = ReflectionTestUtils.getField(buckets, "store");
    this.coalescer =
        Objects.requireNonNull((KeyCoalescer) ReflectionTestUtils.getField(store, "coalescer"));
  }

  /**
   * Sobe uma instância com servidor HTTP real, pool do negócio 10 e Tomcat com 200 threads.
   *
   * @param bucketKey a chave do HMAC do balde, a mesma das outras instâncias
   * @param properties propriedades a mais, no formato {@code nome=valor}
   */
  static ApiInstance start(String bucketKey, String... properties) {
    Map<String, Object> values = new LinkedHashMap<>();
    ApiTestDatabase.register((name, value) -> values.put(name, value.get()), 10, 200);
    values.put("server.port", "0");
    values.put("server.address", "127.0.0.1");
    values.put("okei.environment", "production");
    values.put(HmacKeys.BUCKET_KEY, bucketKey);
    for (String property : properties) {
      int equals = property.indexOf('=');
      values.put(property.substring(0, equals), property.substring(equals + 1));
    }
    ConfigurableApplicationContext context =
        new SpringApplicationBuilder(OkeiApplication.class, ApiTestConfiguration.class)
            .profiles("api")
            .initializers(
                new ApiRole.Initializer(),
                started ->
                    started
                        .getEnvironment()
                        .getPropertySources()
                        .addFirst(new MapPropertySource("apiInstance", values)))
            .run();
    return new ApiInstance(
        Integer.parseInt(
            Objects.requireNonNull(context.getEnvironment().getProperty("local.server.port"))),
        context.getBean(CredentialRateLimiter.class),
        context.getBean(MeterRegistry.class),
        context.getBean(MutableClock.class),
        context);
  }

  /** Contadores de {@code contended}, {@code unavailable} e {@code saturated} da credencial. */
  double[] failures() {
    return new double[] {failure("contended"), failure("unavailable"), failure("saturated")};
  }

  private double failure(String result) {
    return meters
        .find("okei.ratelimit.store_failure")
        .tags("bucket", "credential", "result", result)
        .counters()
        .stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  /** Espera acabar todo comando, também o de quem já venceu o prazo e foi embora. */
  void awaitIdle() {
    long until = System.nanoTime() + AMPLE.toNanos();
    while (busy()) {
      if (System.nanoTime() > until) {
        throw new IllegalStateException("the limiter still has commands in flight");
      }
      Thread.onSpinWait();
    }
  }

  private boolean busy() {
    Map<?, ?> lanes = (Map<?, ?>) ReflectionTestUtils.getField(coalescer, "lanes");
    return !Objects.requireNonNull(lanes).isEmpty();
  }

  /** Repete a requisição até o banco decidir: a primeira conexão do pool já está aberta. */
  void warmUp(String path, String authorization) {
    long until = System.nanoTime() + AMPLE.toNanos();
    double before;
    do {
      if (System.nanoTime() > until) {
        throw new IllegalStateException("the store never decided a request");
      }
      before = total();
      http.get(path, authorization);
    } while (total() > before);
  }

  private double total() {
    double sum = 0;
    for (double each : failures()) {
      sum += each;
    }
    return sum;
  }

  @Override
  public void close() throws Exception {
    resources.close();
  }
}
