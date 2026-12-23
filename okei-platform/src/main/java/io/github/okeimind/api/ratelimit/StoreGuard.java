package io.github.okeimind.api.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Falha aberta do armazenamento dos baldes. Cada consulta roda numa thread do limitador e a
 * requisição espera no máximo o tempo configurado: com erro, demora ou recusa da thread, devolve
 * vazio, incrementa {@value #STORE_FAILURE_METRIC} com a classe do balde e o resultado e registra o
 * sinal {@value #SIGNAL}. A consulta que passou do prazo é interrompida, e o tempo máximo de cada
 * comando no banco devolve a conexão ao pool.
 *
 * <p>O log e a métrica levam só a classe do balde e o resultado. A exceção não vai ao log: a
 * mensagem de um erro do banco pode trazer o valor da chave.
 */
final class StoreGuard implements AutoCloseable {

  /** Métrica das falhas do armazenamento, por classe de balde e resultado. */
  static final String STORE_FAILURE_METRIC = "okei.ratelimit.store_failure";

  /** Sinal de log da falha do armazenamento. */
  static final String SIGNAL = "ratelimit_store_unavailable";

  private static final Logger LOG = LoggerFactory.getLogger(StoreGuard.class);

  private final Duration timeout;
  private final MeterRegistry registry;
  private final ExecutorService executor;

  StoreGuard(Duration timeout, MeterRegistry registry) {
    if (timeout.isNegative() || timeout.isZero()) {
      throw new IllegalArgumentException("store timeout must be positive");
    }
    this.timeout = timeout;
    this.registry = Objects.requireNonNull(registry, "registry");
    this.executor =
        Executors.newCachedThreadPool(
            Thread.ofPlatform().name("okei-ratelimit-", 0).daemon(true).factory());
  }

  /** O resultado da consulta; vazio quando ela falhou, demorou demais ou não pôde rodar. */
  <T> Optional<T> call(String bucketClass, Callable<T> query) {
    Future<T> future;
    try {
      future = executor.submit(query);
    } catch (RejectedExecutionException rejected) {
      return failed(bucketClass, "rejected");
    }
    try {
      return Optional.of(future.get(timeout.toNanos(), TimeUnit.NANOSECONDS));
    } catch (TimeoutException late) {
      future.cancel(true);
      return failed(bucketClass, "timeout");
    } catch (ExecutionException error) {
      return failed(bucketClass, "error");
    } catch (InterruptedException interrupted) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      return failed(bucketClass, "interrupted");
    }
  }

  private <T> Optional<T> failed(String bucketClass, String result) {
    registry.counter(STORE_FAILURE_METRIC, "bucket", bucketClass, "result", result).increment();
    LOG.warn("{} bucket={} result={}", SIGNAL, bucketClass, result);
    return Optional.empty();
  }

  @Override
  public void close() {
    executor.shutdownNow();
  }
}
