package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.shared.TestEnvironments;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

/**
 * O pool do limitador que a aplicação monta segue as propriedades. O endereço do banco não atende:
 * o pool não espera por conexão na subida.
 */
class RateLimitPoolConfigTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withUserConfiguration(RateLimitConfiguration.class)
          .withBean(
              Clock.class, () -> Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC))
          .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
          .withBean(DataSource.class, () -> mock(DataSource.class))
          .withBean(DataSourceProperties.class, RateLimitPoolConfigTest::unreachable)
          .withInitializer(context -> context.getEnvironment().setActiveProfiles("local", "api"))
          .withPropertyValues(TestEnvironments.LOCAL);

  @Test
  void poolHasFourConnectionsAndKeepsTwoIdleByDefault() {
    withPool(
        runner,
        pool -> {
          assertThat(pool.getMaximumPoolSize()).isEqualTo(4);
          assertThat(pool.getMinimumIdle()).isEqualTo(2);
        });
  }

  @Test
  void poolFollowsTheProperties() {
    withPool(
        runner.withPropertyValues(
            "okei.api.rate-limit.pool-size=7", "okei.api.rate-limit.pool-minimum-idle=3"),
        pool -> {
          assertThat(pool.getMaximumPoolSize()).isEqualTo(7);
          assertThat(pool.getMinimumIdle()).isEqualTo(3);
        });
  }

  private static void withPool(ApplicationContextRunner runner, Consumer<HikariDataSource> check) {
    runner.run(context -> {
      assertThat(context).hasNotFailed();
      Object pool = ReflectionTestUtils.getField(context.getBean(LimiterStore.class), "rows");
      assertThat(pool).isInstanceOf(HikariDataSource.class);
      check.accept((HikariDataSource) pool);
    });
  }

  private static DataSourceProperties unreachable() {
    DataSourceProperties properties = new DataSourceProperties();
    properties.setUrl("jdbc:postgresql://127.0.0.1:1/none");
    properties.setUsername("nobody");
    properties.setPassword("");
    return properties;
  }
}
