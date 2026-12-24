package io.github.okeimind.shared;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Na subida, confere o papel de cada conexão de runtime do processo: o banco principal, o keystore
 * ({@code api}, {@code worker} e {@code seal}) e a reescrita do keystore ({@code worker}). Pega a
 * concessão feita depois das migrações, que elas não veem. A lista vem de {@link
 * ExpectedRoleMemberships}.
 *
 * <p>Recusa a subida quando o papel não é de runtime, é membro direto de um papel fora da lista ou
 * tem um atributo que amplia poder, e quando um papel dono do banco tem outro membro além do papel
 * que aplica as migrações, cujo nome vem da propriedade de {@link RoleDatabase}. Uma filiação
 * indireta exige uma direta, e por isso a direta basta.
 *
 * <p>Fora do modo local, a propriedade ausente, o banco fora do ar e a consulta que falha também
 * recusam. No modo local, o banco fora do ar e o papel fora da lista só geram um aviso no log; o
 * papel da lista é conferido como fora dele.
 *
 * <p>A conferência abre uma conexão própria com as credenciais do pool, e não uma do pool, que
 * escreveria no log a falha do driver. Sem o bean do pool, tirado por {@code
 * spring.autoconfigure.exclude}, valem as propriedades da conexão. Roda depois de todos os beans
 * criados, porque no modo local a própria subida aplica as migrações, e antes do servidor HTTP e de
 * qualquer tarefa agendada.
 */
public final class DatabaseRoleStartupCheck implements SmartInitializingSingleton {

  private static final Logger LOG = LoggerFactory.getLogger(DatabaseRoleStartupCheck.class);

  private static final Profiles WITH_KEYSTORE = Profiles.of("api | worker | seal");
  private static final Profiles WITH_KEYSTORE_MAINTENANCE = Profiles.of("worker");

  private static final String MAIN = "spring.datasource.";
  private static final String KEYSTORE = "okei.keystore.datasource.";
  private static final String MAINTENANCE = "okei.keystore.maintenance.";

  /** Segundos do driver para conectar e para esperar cada resposta. */
  private static final String TIMEOUT_SECONDS = "10";

  private final ListableBeanFactory beans;
  private final Environment environment;

  public DatabaseRoleStartupCheck(ListableBeanFactory beans, Environment environment) {
    this.beans = Objects.requireNonNull(beans, "beans");
    this.environment = Objects.requireNonNull(environment, "environment");
  }

  /** Uma conexão de runtime do processo. */
  private record RuntimeConnection(RoleDatabase database, ConnectionSource source) {}

  @FunctionalInterface
  interface ConnectionSource {
    Connection open() throws SQLException;
  }

  @Override
  public void afterSingletonsInstantiated() {
    boolean localMode = LocalEnvironmentGuard.isLocalMode(environment);
    for (RuntimeConnection connection : connections()) {
      check(
          connection.database(),
          connection.source(),
          environment.getProperty(connection.database().migrationRoleProperty()),
          localMode);
    }
  }

  private List<RuntimeConnection> connections() {
    List<RuntimeConnection> connections = new ArrayList<>();
    Map<String, DataSource> pools = beans.getBeansOfType(DataSource.class);
    pools
        .values()
        .forEach(pool -> connections.add(new RuntimeConnection(RoleDatabase.MAIN, sourceOf(pool))));
    if (pools.isEmpty()) {
      addConfigured(connections, RoleDatabase.MAIN, MAIN, environment.getProperty(MAIN + "url"));
    }
    String keystoreUrl = environment.getProperty(KEYSTORE + "url");
    if (environment.acceptsProfiles(WITH_KEYSTORE)) {
      addConfigured(connections, RoleDatabase.KEYSTORE, KEYSTORE, keystoreUrl);
    }
    if (environment.acceptsProfiles(WITH_KEYSTORE_MAINTENANCE)
        && environment.getProperty(MAINTENANCE + "username") != null) {
      String url = environment.getProperty(MAINTENANCE + "url");
      addConfigured(
          connections, RoleDatabase.KEYSTORE, MAINTENANCE, url == null ? keystoreUrl : url);
    }
    return connections;
  }

  private void addConfigured(
      List<RuntimeConnection> connections,
      RoleDatabase database,
      String prefix,
      @Nullable String url) {
    if (url == null || url.isBlank()) {
      return;
    }
    String username = environment.getProperty(prefix + "username");
    String password = environment.getProperty(prefix + "password");
    connections.add(
        new RuntimeConnection(database, () -> connect(url, username, password, new Properties())));
  }

  private static ConnectionSource sourceOf(DataSource pool) {
    return () -> {
      if (pool.isWrapperFor(HikariDataSource.class)) {
        HikariDataSource hikari = pool.unwrap(HikariDataSource.class);
        String url = hikari.getJdbcUrl();
        if (url != null) {
          return connect(
              url, hikari.getUsername(), hikari.getPassword(), hikari.getDataSourceProperties());
        }
      }
      return pool.getConnection();
    };
  }

  private static Connection connect(
      String url, @Nullable String username, @Nullable String password, Properties driver)
      throws SQLException {
    Properties properties = new Properties();
    properties.setProperty("loginTimeout", TIMEOUT_SECONDS);
    properties.setProperty("connectTimeout", TIMEOUT_SECONDS);
    properties.setProperty("socketTimeout", TIMEOUT_SECONDS);
    properties.putAll(driver);
    if (username != null) {
      properties.setProperty("user", username);
    }
    if (password != null) {
      properties.setProperty("password", password);
    }
    return DriverManager.getConnection(url, properties);
  }

  /** Lê o papel da conexão e o confere. */
  static void check(
      RoleDatabase database,
      ConnectionSource source,
      @Nullable String migrationRole,
      boolean localMode) {
    String administrator = migrationRole == null || migrationRole.isBlank() ? null : migrationRole;
    if (administrator == null && !localMode) {
      throw new DatabaseRoleRefusedException(
          database.migrationRoleProperty()
              + " is required outside the local mode. It names the role that applies the"
              + " migrations of the "
              + database.title()
              + ", the only one that may be a member of the owner roles.");
    }
    ConnectionRole role;
    try (Connection connection = source.open()) {
      role = ConnectionRole.read(connection, ExpectedRoleMemberships.ownerRoles(database));
    } catch (SQLException | RuntimeException failure) {
      String reason =
          "the connection role of the "
              + database.title()
              + " could not be checked ("
              + sqlState(failure)
              + ").";
      if (localMode) {
        LOG.warn("Local mode: {}", reason);
        return;
      }
      throw new DatabaseRoleRefusedException(reason);
    }
    judge(database, role, administrator, localMode);
  }

  private static String sqlState(Exception failure) {
    String state = failure instanceof SQLException sql ? sql.getSQLState() : null;
    return state != null && state.matches("[0-9A-Z]{5}") ? "SQLSTATE " + state : "no SQLSTATE";
  }

  /** Compara o que veio do catálogo com a lista. */
  static void judge(
      RoleDatabase database,
      ConnectionRole role,
      @Nullable String administrator,
      boolean localMode) {
    if (!ExpectedRoleMemberships.runtimeRoles(database).contains(role.name())) {
      if (localMode) {
        LOG.warn(
            "Local mode: the connection role of the {} is not a known runtime role; its"
                + " memberships and attributes were not checked.",
            database.title());
        return;
      }
      throw new DatabaseRoleRefusedException(
          "role "
              + role.name()
              + " is not a known runtime role of the "
              + database.title()
              + ". Connect with the runtime role of the process.");
    }
    requireNothingExtra(
        role.name(),
        "is a member of ",
        role.memberOf(),
        ExpectedRoleMemberships.of(role.name()),
        ". Revoke the membership and start again.");
    requireNothingExtra(
        role.name(),
        "has the attribute ",
        role.attributes(),
        ExpectedRoleMemberships.attributesOf(role.name()),
        ". Remove it with ALTER ROLE and start again.");
    role.ownerMembers()
        .forEach((owner, members) ->
            requireOnlyTheAdministrator(database, owner, members, administrator));
  }

  private static void requireNothingExtra(
      String role, String verb, SortedSet<String> actual, Set<String> expected, String remedy) {
    SortedSet<String> extra = new TreeSet<>(actual);
    extra.removeAll(expected);
    if (!extra.isEmpty()) {
      throw new DatabaseRoleRefusedException(
          "role " + role + " " + verb + String.join(", ", extra) + remedy);
    }
  }

  /**
   * Um papel da lista nunca é membro de um papel dono. Fora ele, só o administrador que aplica as
   * migrações; no modo local, sem a propriedade, vale um membro só.
   */
  private static void requireOnlyTheAdministrator(
      RoleDatabase database,
      String owner,
      SortedSet<String> members,
      @Nullable String administrator) {
    SortedSet<String> extra = new TreeSet<>(members);
    if (administrator == null) {
      extra.removeIf(member -> !ExpectedRoleMemberships.all().containsKey(member));
      if (extra.isEmpty() && members.size() > 1) {
        extra.addAll(members);
      }
    } else if (!ExpectedRoleMemberships.all().containsKey(administrator)) {
      extra.remove(administrator);
    }
    if (!extra.isEmpty()) {
      throw new DatabaseRoleRefusedException(
          "owner role "
              + owner
              + " has the member "
              + String.join(", ", extra)
              + ". Only the role named in "
              + database.migrationRoleProperty()
              + " may be a member of it. Revoke the membership and start again.");
    }
  }
}
