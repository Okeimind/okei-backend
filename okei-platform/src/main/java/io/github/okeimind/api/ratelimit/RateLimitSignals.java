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
 *   <li>{@value #DECISION_METRIC}: decisão que não é falha do armazenamento, com {@code result} da
 *       lista fechada {@link DecisionResult}.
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

  /** Resultados de {@value #DECISION_METRIC}. */
  enum DecisionResult {
    /** O grupo de espera da chave estava cheio: 429 sem SQL. */
    QUEUE_FULL("queue_full"),
    /**
     * A tabela estava no teto de baldes de {@code key_id}, ou a instância já tinha criado as linhas
     * do minuto dessa classe: a chave nova gastou do balde de transbordo na tabela.
     */
    TABLE_FULL("table_full"),
    /**
     * O mapa local estava no teto, ou a instância já tinha criado as linhas do minuto de uma classe
     * por endereço em IPv4: a chave nova seguiu sem limite ou gastou do balde de transbordo da
     * instância.
     */
    LOCAL_FULL("local_full"),
    /**
     * A instância já tinha criado as linhas do minuto da classe em IPv6: decidiu o balde do bloco
     * de 48 bits do endereço, que aprovou ou recusou.
     */
    PREFIX_BUCKET("prefix_bucket"),
    /**
     * O mesmo, com o mapa de blocos no teto: a requisição seguiu sem limite ou gastou do balde de
     * transbordo da instância. Não conta também em {@link #LOCAL_FULL}.
     */
    PREFIX_FULL("prefix_full");

    private final String label;

    DecisionResult(String label) {
      this.label = label;
    }

    /** Rótulo da métrica. */
    String label() {
      return label;
    }
  }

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
    decision(bucketClass, DecisionResult.QUEUE_FULL);
  }

  /** A tabela não tinha lugar para o balde da chave, que gastou do transbordo da classe. */
  void tableFull(BucketClass bucketClass) {
    decision(bucketClass, DecisionResult.TABLE_FULL);
  }

  void localFull(BucketClass bucketClass) {
    decision(bucketClass, DecisionResult.LOCAL_FULL);
  }

  void prefixBucket(BucketClass bucketClass) {
    decision(bucketClass, DecisionResult.PREFIX_BUCKET);
  }

  void prefixFull(BucketClass bucketClass) {
    decision(bucketClass, DecisionResult.PREFIX_FULL);
  }

  private void decision(BucketClass bucketClass, DecisionResult result) {
    registry
        .counter(DECISION_METRIC, "bucket", bucketClass.label(), "result", result.label())
        .increment();
  }
}
