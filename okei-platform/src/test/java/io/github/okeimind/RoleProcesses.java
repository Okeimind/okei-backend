package io.github.okeimind;

import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.cli.OpsToolHarness;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.shared.adapters.worm.CompliantWormConfiguration;
import io.github.okeimind.shared.outbound.TestOutbound;
import io.github.okeimind.shared.pdf.gate.TestPdfGate;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Processos de cada papel como em produção, fora do modo local, sobre os dois bancos de teste já
 * migrados. O pool principal tem duas conexões, e a fila do worker não roda sozinha.
 */
public final class RoleProcesses {

  /** Os processos, com o papel de cada um no banco principal. */
  public static final Map<String, String> MAIN_ROLES =
      Map.of(
          "api", "app_api",
          "worker", "app_worker",
          "seal", "app_seal",
          "validator", "app_validator",
          "ops", "app_ops");

  private final MigratedPostgres database;
  private final KeystorePostgres keystore;

  public RoleProcesses(MigratedPostgres database, KeystorePostgres keystore) {
    this.database = database;
    this.keystore = keystore;
  }

  /**
   * Sobe o processo com o papel dele.
   *
   * @param extra propriedades {@code nome=valor}, que vencem as do processo
   */
  public ConfigurableApplicationContext start(String process, String... extra) throws SQLException {
    return start(process, List.of(process), MAIN_ROLES.get(process), extra);
  }

  ConfigurableApplicationContext start(
      String process, List<String> profiles, String role, String... extra) throws SQLException {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("okei.environment", "production");
    properties.put("okei.database.migration-role", "okei_admin");
    if (process.equals("ops")) {
      put(properties, extra);
      return new OpsToolHarness(database, properties).open();
    }
    properties.put("server.port", "0");
    properties.put("server.address", "127.0.0.1");
    properties.put("spring.autoconfigure.exclude", "");
    properties.put("spring.flyway.enabled", "false");
    properties.put("spring.datasource.url", database.container().getJdbcUrl());
    properties.put("spring.datasource.username", role);
    properties.put(
        "spring.datasource.password",
        role.equals(database.container().getUsername())
            ? database.container().getPassword()
            : database.passwordOf(role));
    properties.put("spring.datasource.hikari.maximum-pool-size", "2");
    if (!process.equals("validator")) {
      properties.put("okei.keystore.migration-role", "okei_keystore_admin");
      properties.put("okei.keystore.datasource.url", keystore.jdbcUrl());
      properties.put("okei.keystore.datasource.username", "ks_app");
      properties.put("okei.keystore.datasource.password", keystore.passwordOf("ks_app"));
    }
    if (!process.equals("worker")) {
      TestPdfGate.register(properties::put);
    }
    SpringApplicationBuilder application = new SpringApplicationBuilder(OkeiApplication.class);
    if (!process.equals("validator")) {
      application.initializers(KeystoreTestSupport.inMemoryKms());
    }
    switch (process) {
      case "api" -> {
        properties.put(HmacKeys.CURSOR_KEY, TestCursorKeys.generated());
        properties.put(HmacKeys.BUCKET_KEY, TestCursorKeys.generated());
      }
      case "worker" -> {
        application.sources(CompliantWormConfiguration.class);
        application.initializers(TestOutbound.fixedLookup());
        ProfilesHealthTest.registerTsa((name, value) -> properties.put(name, value.get()));
        properties.put("okei.worm.minimum-retention", "P3650D");
        properties.put("okei.jobs.poll-interval", "1h");
        properties.put("okei.keystore.maintenance.username", "ks_maintainer");
        properties.put("okei.keystore.maintenance.password", keystore.passwordOf("ks_maintainer"));
      }
      case "seal" -> {
        application.initializers(TestOutbound.fixedLookup());
        ProfilesHealthTest.registerTsa((name, value) -> properties.put(name, value.get()));
      }
      default -> {}
    }
    put(properties, extra);
    return application
        .profiles(profiles.toArray(String[]::new))
        .run(
            properties.entrySet().stream()
                .map(property -> "--" + property.getKey() + "=" + property.getValue())
                .toArray(String[]::new));
  }

  private static void put(Map<String, Object> properties, String... extra) {
    for (String property : extra) {
      int equals = property.indexOf('=');
      properties.put(property.substring(0, equals), property.substring(equals + 1));
    }
  }
}
