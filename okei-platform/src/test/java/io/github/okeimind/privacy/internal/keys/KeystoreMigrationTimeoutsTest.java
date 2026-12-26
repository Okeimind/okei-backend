package io.github.okeimind.privacy.internal.keys;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.DatabaseTimeoutsRefusedException;
import java.util.Map;
import org.flywaydb.core.internal.jdbc.DriverDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.mock.env.MockEnvironment;

/** As migrações do keystore abrem a conexão com prazo e não têm prazo de socket. */
class KeystoreMigrationTimeoutsTest {

  private static final String URL = "jdbc:postgresql://127.0.0.1:1/none";

  private final MockEnvironment environment = new MockEnvironment();

  KeystoreMigrationTimeoutsTest() {
    environment.setConversionService(new ApplicationConversionService());
    environment.setProperty("okei.keystore.flyway.user", "nobody");
    environment.setProperty("okei.keystore.flyway.password", "none");
  }

  @Test
  void connectionHasOnlyAConnectTimeout() {
    assertThat(properties())
        .containsOnly(Map.entry("connectTimeout", "10"), Map.entry("tcpKeepAlive", "true"));
  }

  @Test
  void propertyReplacesTheDefault() {
    environment.setProperty("okei.keystore.flyway.connect-timeout", "4s");

    assertThat(properties()).containsEntry("connectTimeout", "4");
  }

  @Test
  void zeroIsRefused() {
    environment.setProperty("okei.keystore.flyway.connect-timeout", "0s");

    assertThatThrownBy(this::properties)
        .isInstanceOf(DatabaseTimeoutsRefusedException.class)
        .hasMessage(
            "Refusing to start: okei.keystore.flyway.connect-timeout must be greater than zero.");
  }

  private Map<String, String> properties() {
    return ((DriverDataSource) KeysAutoConfiguration.migrations(environment, URL).getDataSource())
        .getAdditionalProperties();
  }
}
