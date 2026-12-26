package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Os ajustes dos papéis de runtime do keystore, com a cadeia aplicada pelo administrador sem
 * superusuário. O ajuste é do cluster: a classe tem o próprio contêiner, porque outro teste que
 * migrasse um segundo banco só até o meio da cadeia mudaria os valores daqui.
 */
@Testcontainers
class KeystoreRoleTimeoutsIT {

  @Container private static final PostgreSQLContainer POSTGRES = KeystorePostgres.newContainer();

  private static KeystorePostgres keystore;

  @BeforeAll
  static void migrate() throws SQLException {
    try (Connection superuser = POSTGRES.createConnection("");
        Statement statement = superuser.createStatement()) {
      statement.execute("CREATE ROLE other_application LOGIN");
      statement.execute("ALTER ROLE other_application SET statement_timeout = '7min'");
    }
    keystore = KeystorePostgres.migrateAsManagedAdministrator(POSTGRES);
  }

  /** O catálogo inteiro: nenhum outro papel ganha ajuste, e nenhum vale só num banco. */
  @Test
  void catalogHasExactlyTheSettingsOfTheRuntimeRoles() throws SQLException {
    List<String> found = new ArrayList<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet row =
            statement.executeQuery(
                "SELECT s.setdatabase, s.setrole::regrole, unnest(s.setconfig)"
                    + " FROM pg_db_role_setting s")) {
      while (row.next()) {
        found.add(row.getLong(1) + " " + row.getString(2) + " " + row.getString(3));
      }
    }

    assertThat(found)
        .containsExactlyInAnyOrder(
            "0 ks_app idle_in_transaction_session_timeout=30s",
            "0 ks_app lock_timeout=1s",
            "0 ks_app plan_cache_mode=force_custom_plan",
            "0 ks_app statement_timeout=3s",
            "0 ks_maintainer idle_in_transaction_session_timeout=30s",
            "0 ks_maintainer statement_timeout=30s",
            "0 other_application statement_timeout=7min");
  }

  /**
   * Com o prazo do comando e o da transação parada, nenhuma sessão do runtime segura o horizonte de
   * limpeza além deles, e a reescrita não copia tupla morta por causa dela. O {@code ks_maintainer}
   * não tem prazo de trava no papel: ele é da sessão da reescrita.
   */
  @ParameterizedTest
  @CsvSource({"ks_app, 3s, 1s, 30s", "ks_maintainer, 30s, 0, 30s"})
  void connectionOfTheRoleGetsItsTimeouts(
      String role, String statementTimeout, String lockTimeout, String idleTimeout)
      throws SQLException {
    try (Connection connection = keystore.connectAs(role);
        Statement statement = connection.createStatement();
        ResultSet row =
            statement.executeQuery(
                "SELECT current_setting('statement_timeout'), current_setting('lock_timeout'),"
                    + " current_setting('idle_in_transaction_session_timeout')")) {
      row.next();
      assertThat(row.getString(1)).isEqualTo(statementTimeout);
      assertThat(row.getString(2)).isEqualTo(lockTimeout);
      assertThat(row.getString(3)).isEqualTo(idleTimeout);
    }
  }
}
