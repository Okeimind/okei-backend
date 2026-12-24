package io.github.okeimind.api.ratelimit;

import io.github.okeimind.api.internal.ratelimit.BucketAdmission;
import io.github.okeimind.api.internal.ratelimit.BucketCeiling;
import io.github.okeimind.api.internal.ratelimit.KeyCoalescer;
import io.github.okeimind.api.internal.ratelimit.NewKeyRateCeiling;
import io.github.okeimind.api.internal.ratelimit.PostgresBucketTable;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;

/**
 * O armazenamento dos baldes globais, um só para todas as classes: o coalescedor por chave, com o
 * pool e o executor do limitador, e o prazo de cada requisição. Sem banco na aplicação, não há
 * coalescedor, e nenhuma classe limita.
 */
final class LimiterStore implements AutoCloseable {

  private final @Nullable KeyCoalescer coalescer;
  private final @Nullable DataSource rows;
  private final Duration timeout;
  private final AutoCloseable resources;

  /**
   * @param coalescer o coalescedor por chave; nulo sem banco
   * @param rows o pool do limitador, para olhar as linhas de uma classe com teto; nulo sem banco
   * @param timeout prazo de cada requisição, contado da chegada
   * @param resources o que fechar com o limitador
   */
  LimiterStore(
      @Nullable KeyCoalescer coalescer,
      @Nullable DataSource rows,
      Duration timeout,
      AutoCloseable resources) {
    this.coalescer = coalescer;
    this.rows = rows;
    this.timeout = Objects.requireNonNull(timeout, "timeout");
    this.resources = Objects.requireNonNull(resources, "resources");
  }

  @Nullable KeyCoalescer coalescer() {
    return coalescer;
  }

  /**
   * Os dois tetos da classe cujas chaves começam por {@code prefix}: {@code maxBuckets} linhas na
   * tabela e {@code maxPerMinute} linhas novas por minuto, criadas por esta instância.
   */
  BucketAdmission ceilings(byte[] prefix, int maxBuckets, int maxPerMinute, Clock clock) {
    if (rows == null) {
      return BucketAdmission.ANY;
    }
    PostgresBucketTable table = new PostgresBucketTable(rows, prefix);
    BucketCeiling ceiling = new BucketCeiling(table, maxBuckets, clock);
    return new NewKeyRateCeiling(table::contains, maxPerMinute, clock, ceiling::reserve);
  }

  /** Teto de {@code maxPerMinute} linhas novas por minuto, criadas por esta instância. */
  BucketAdmission newKeyRateCeiling(int maxPerMinute, Clock clock) {
    return rows == null
        ? BucketAdmission.ANY
        : new NewKeyRateCeiling(PostgresBucketTable.lookup(rows), maxPerMinute, clock);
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
