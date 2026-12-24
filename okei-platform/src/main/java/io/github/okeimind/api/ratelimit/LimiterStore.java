package io.github.okeimind.api.ratelimit;

import io.github.okeimind.api.internal.ratelimit.KeyCoalescer;
import java.time.Duration;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * O armazenamento dos baldes globais, um só para todas as classes: o coalescedor por chave, com o
 * pool e o executor do limitador, e o prazo de cada requisição. Sem banco na aplicação, não há
 * coalescedor, e nenhuma classe limita.
 */
final class LimiterStore implements AutoCloseable {

  private final @Nullable KeyCoalescer coalescer;
  private final Duration timeout;
  private final AutoCloseable resources;

  LimiterStore(@Nullable KeyCoalescer coalescer, Duration timeout, AutoCloseable resources) {
    this.coalescer = coalescer;
    this.timeout = Objects.requireNonNull(timeout, "timeout");
    this.resources = Objects.requireNonNull(resources, "resources");
  }

  @Nullable KeyCoalescer coalescer() {
    return coalescer;
  }

  /** O prazo da requisição que chega agora, pelo {@link System#nanoTime}. */
  long deadline() {
    return System.nanoTime() + timeout.toNanos();
  }

  @Override
  public void close() throws Exception {
    resources.close();
  }
}
