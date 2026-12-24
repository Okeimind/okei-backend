package io.github.okeimind.api.internal.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Conexões do pool do limitador, sem banco: parado, ele mantém uma, e não o pool inteiro. O limite
 * de conexões do PostgreSQL é um só para todas as instâncias e todos os papéis.
 */
class LimiterDataSourceTest {

  @ParameterizedTest
  @ValueSource(ints = {1, 4, 16})
  void idlePoolKeepsOneConnectionWhateverItsSize(int size) {
    try (HikariDataSource pool =
        LimiterDataSource.create(
            "jdbc:postgresql://127.0.0.1:1/none",
            "nobody",
            "",
            size,
            Duration.ofMillis(100),
            Duration.ofMillis(150))) {
      assertThat(pool.getMinimumIdle()).isEqualTo(1);
      assertThat(pool.getMaximumPoolSize()).isEqualTo(size);
      assertThat(pool.getHikariPoolMXBean().getTotalConnections()).isZero();
    }
  }
}
