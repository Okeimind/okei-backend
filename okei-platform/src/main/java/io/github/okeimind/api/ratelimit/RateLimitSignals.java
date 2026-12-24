package io.github.okeimind.api.ratelimit;

import io.github.okeimind.api.internal.ratelimit.StoreResult.FailureClass;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Métricas e sinal de log do limitador. Os rótulos são só a classe do balde e o resultado; nenhum
 * identificador, endereço ou exceção vai à métrica ou ao log.
 *
 * <ul>
 *   <li>{@value #STORE_FAILURE_METRIC}: consulta que não voltou com o balde global, com {@code
 *       result} {@code contended}, {@code unavailable} ou {@code saturated}.
 *   <li>{@value #DECISION_METRIC}: decisão que não é falha do armazenamento, com {@code result}
 *       {@code queue_full} (grupo da chave cheio) ou {@code local_full} (mapa local da classe no
 *       teto: a chave nova seguiu sem limite ou gastou do balde de transbordo da classe).
 *   <li>Linha {@value #SIGNAL} para {@code unavailable} e {@code saturated}. A {@code contended}
 *       fica só na métrica, porque quem a provoca é a rajada, e a linha por requisição faria do log
 *       um amplificador.
 * </ul>
 */
final class RateLimitSignals {

  /** Consultas sem o balde global, por classe de balde e resultado. */
  static final String STORE_FAILURE_METRIC = "okei.ratelimit.store_failure";

  /** Decisões fora do balde global que não são falha do armazenamento. */
  static final String DECISION_METRIC = "okei.ratelimit.decision";

  /** Sinal de log do armazenamento fora do ar ou sem vaga. */
  static final String SIGNAL = "ratelimit_store_unavailable";

  private static final Logger LOG = LoggerFactory.getLogger(RateLimitSignals.class);

  private final MeterRegistry registry;

  RateLimitSignals(MeterRegistry registry) {
    this.registry = Objects.requireNonNull(registry, "registry");
  }

  void storeFailure(BucketClass bucketClass, FailureClass failure) {
    registry
        .counter(STORE_FAILURE_METRIC, "bucket", bucketClass.label(), "result", failure.label())
        .increment();
    if (failure != FailureClass.CONTENDED) {
      LOG.warn("{} bucket={} result={}", SIGNAL, bucketClass.label(), failure.label());
    }
  }

  void queueFull(BucketClass bucketClass) {
    decision(bucketClass, "queue_full");
  }

  /** A tabela não tinha lugar para o balde da chave, que gastou do transbordo da classe. */
  void tableFull(BucketClass bucketClass) {
    decision(bucketClass, "table_full");
  }

  void localFull(BucketClass bucketClass) {
    decision(bucketClass, "local_full");
  }

  private void decision(BucketClass bucketClass, String result) {
    registry.counter(DECISION_METRIC, "bucket", bucketClass.label(), "result", result).increment();
  }
}
