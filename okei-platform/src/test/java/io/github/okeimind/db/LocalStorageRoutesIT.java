package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.testing.LocalPorts;
import io.github.okeimind.testing.LocalPorts.Port;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * As rotas de storage do perfil local ({@code classpath:db/local}) sobre as migrações reais, como o
 * Flyway do perfil local as aplica: as oito combinações, no formato de endpoint que a V4 aceita, e
 * a mesma gravação a cada migrate. O endpoint vem do placeholder {@code okei_s3_endpoint}, com a
 * porta do S3 do {@link LocalPorts}, como o perfil local o define.
 */
@Testcontainers
class LocalStorageRoutesIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final String ENDPOINT =
      LocalPorts.of(
              Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
                  .toAbsolutePath()
                  .getParent())
          .localhostUrl(Port.S3);

  private static final Map<String, String> PLACEHOLDERS = Map.of("okei_s3_endpoint", ENDPOINT);

  @Test
  void localProfileWritesTheEightRoutesAndRewritesThemOnEveryMigrate() throws SQLException {
    MigratedPostgres.migrate(POSTGRES.getJdbcUrl(), POSTGRES, PLACEHOLDERS, "classpath:db/local");
    List<String> first = routes();

    assertThat(first)
        .containsExactlyInAnyOrder(
            route("production", "documents"),
            route("production", "manifests"),
            route("production", "evidence-images"),
            route("production", "anchors"),
            route("sandbox", "documents"),
            route("sandbox", "manifests"),
            route("sandbox", "evidence-images"),
            route("sandbox", "anchors"));
    List<String> ids = ids();

    try (Connection admin = admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "UPDATE public.storage_location SET endpoint = 'http://localhost:19999'"
              + " WHERE environment = 'sandbox' AND data_class = 'anchors'");
    }
    MigratedPostgres.migrate(POSTGRES.getJdbcUrl(), POSTGRES, PLACEHOLDERS, "classpath:db/local");

    assertThat(routes()).isEqualTo(first);
    assertThat(ids()).isEqualTo(ids);
    try (Connection admin = admin();
        Statement statement = admin.createStatement();
        ResultSet history =
            statement.executeQuery(
                "SELECT count(*) FROM flyway_schema_history WHERE script LIKE '%afterMigrate%'")) {
      history.next();
      assertThat(history.getInt(1)).as("callback fora do histórico").isZero();
    }
  }

  private static String route(String environment, String dataClass) {
    return environment
        + " "
        + dataClass
        + " seaweedfs "
        + ENDPOINT
        + " us-east-1 okei-"
        + environment
        + "-"
        + dataClass;
  }

  private static Connection admin() throws SQLException {
    return DriverManager.getConnection(
        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
  }

  private static List<String> routes() throws SQLException {
    return strings(
        "SELECT environment || ' ' || data_class || ' ' || provider || ' ' || endpoint || ' '"
            + " || region || ' ' || bucket FROM public.storage_location"
            + " ORDER BY environment, data_class");
  }

  private static List<String> ids() throws SQLException {
    return strings("SELECT id::text FROM public.storage_location ORDER BY environment, data_class");
  }

  private static List<String> strings(String sql) throws SQLException {
    List<String> values = new ArrayList<>();
    try (Connection admin = admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }
}
