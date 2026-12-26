package io.github.okeimind.shared;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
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
 * <p>Recusa a subida quando a conexão entra com um papel e age com outro, porque um {@code RESET
 * ROLE} devolve o poder do primeiro; quando o papel não é de runtime; e quando ele, ou um papel
 * dono do banco, é membro direto de um papel fora da lista ou tem um atributo a mais. Recusa também
 * o papel dono sem um atributo de que as funções dele precisam, ou com outro membro além do papel
 * que aplica as migrações, cujo nome vem da propriedade de {@link RoleDatabase}. Uma filiação
 * indireta exige uma direta, e por isso a direta basta.
 *
 * <p>O limitador do {@code api} tem um pool próprio, que não é bean e conecta com {@code
 * spring.datasource}. O endereço e o usuário dele precisam ser os do pool conferido.
 *
 * <p>Fora do modo local, a propriedade ausente, o banco fora do ar e a consulta que falha também
 * recusam. No modo local, o banco fora do ar e o papel fora da lista só geram um aviso no log; o
 * papel da lista é conferido como fora dele.
 *
 * <p>A conferência abre uma conexão própria com as credenciais e o comando inicial do pool, e não
 * uma do pool, que escreveria no log a falha do driver. Sem o bean do pool, tirado por {@code
 * spring.autoconfigure.exclude}, valem as propriedades da conexão. Roda depois de todos os beans
 * criados, porque no modo local a própria subida aplica as migrações, e antes do servidor HTTP e de
 * qualquer tarefa agendada.
 */
public final class DatabaseRoleStartupCheck implements SmartInitializingSingleton {

  private static final Logger LOG = LoggerFactory.getLogger(DatabaseRoleStartupCheck.class);

  private static final Profiles WITH_LIMITER = Profiles.of("api");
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
    pools.values().forEach(DatabaseRoleStartupCheck::requireTheAddressAndUserOfThePool);
    if (environment.acceptsProfiles(WITH_LIMITER)) {
      pools.values().forEach(this::requireTheConnectionOfTheLimiter);
    }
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

  /**
   * Com um {@code DataSource} ou um provedor de credenciais próprio, o pool ignora a URL ou o
   * usuário com que a conferência conecta, e ela leria outro papel.
   */
  private static void requireTheAddressAndUserOfThePool(DataSource pool) {
    HikariDataSource hikari = hikariOf(pool);
    if (hikari != null
        && (hikari.getDataSourceClassName() != null || hikari.getCredentialsProvider() != null)) {
      throw new DatabaseRoleRefusedException(
          "spring.datasource.hikari.data-source-class-name and"
              + " spring.datasource.hikari.credentials-provider-class-name are not supported: the"
              + " pool would not connect with the address or the user that is checked. Use"
              + " spring.datasource.url, username and password.");
    }
  }

  /** O limitador conecta com as propriedades, e a conferência lê o papel do pool. */
  private void requireTheConnectionOfTheLimiter(DataSource pool) {
    HikariDataSource checked = hikariOf(pool);
    if (checked == null) {
      return;
    }
    String limiter = environment.getProperty(MAIN + "username");
    if (!Objects.equals(limiter, checked.getUsername())) {
      throw new DatabaseRoleRefusedException(
          "the rate limiter connects to the main database as "
              + limiter
              + " and the connection pool as "
              + checked.getUsername()
              + ". Use the same user in spring.datasource.username and"
              + " spring.datasource.hikari.username.");
    }
    // O usuário também pode vir na URL, e lá ele vence a propriedade.
    if (!Objects.equals(environment.getProperty(MAIN + "url"), checked.getJdbcUrl())) {
      throw new DatabaseRoleRefusedException(
          "the rate limiter and the connection pool of the main database have different addresses."
              + " Use the same one in spring.datasource.url and spring.datasource.hikari.jdbc-url.");
    }
  }

  static @Nullable HikariDataSource hikariOf(DataSource pool) {
    try {
      return pool.isWrapperFor(HikariDataSource.class) ? pool.unwrap(HikariDataSource.class) : null;
    } catch (SQLException failure) {
      return null;
    }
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
      HikariDataSource hikari = hikariOf(pool);
      return hikari == null ? pool.getConnection() : open(hikari);
    };
  }

  /** Uma conexão igual às do pool, aberta fora dele. */
  static Connection open(HikariDataSource pool) throws SQLException {
    String url = pool.getJdbcUrl();
    if (url == null) {
      return pool.getConnection();
    }
    Connection connection =
        connect(url, pool.getUsername(), pool.getPassword(), pool.getDataSourceProperties());
    try {
      runInitialCommand(connection, pool.getConnectionInitSql());
      return connection;
    } catch (SQLException | RuntimeException failure) {
      connection.close();
      throw failure;
    }
  }

  /** O pool roda este comando em cada conexão nova, e ele pode trocar o papel dela. */
  private static void runInitialCommand(Connection connection, @Nullable String sql)
      throws SQLException {
    if (sql != null) {
      try (Statement statement = connection.createStatement()) {
        statement.execute(sql);
      }
    }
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

  static String sqlState(Exception failure) {
    String state = failure instanceof SQLException sql ? sql.getSQLState() : null;
    return state != null && state.matches("[0-9A-Z]{5}") ? "SQLSTATE " + state : "no SQLSTATE";
  }

  /** Compara o que veio do catálogo com a lista. */
  static void judge(
      RoleDatabase database,
      ConnectionRole role,
      @Nullable String administrator,
      boolean localMode) {
    requireOneIdentity(database, role);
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
    requireNothingExtra("role ", role.name(), role.power());
    for (String owner : new TreeSet<>(ExpectedRoleMemberships.ownerRoles(database))) {
      ConnectionRole.Power power = role.ownerPower().get(owner);
      if (power != null) {
        requireNothingExtra("owner role ", owner, power);
      }
      requireTheNeededAttributes(owner, power);
    }
    role.ownerMembers()
        .forEach((owner, members) ->
            requireOnlyTheAdministrator(database, owner, members, administrator));
  }

  /** A conexão que entra com um papel e age com outro volta ao primeiro quando quiser. */
  private static void requireOneIdentity(RoleDatabase database, ConnectionRole role) {
    if (!role.otherNames().isEmpty()) {
      throw new DatabaseRoleRefusedException(
          "the connection to the "
              + database.title()
              + " acts as "
              + role.name()
              + " but its session belongs to "
              + String.join(", ", role.otherNames())
              + ". Connect with the runtime role of the process, without changing the role of the"
              + " session.");
    }
  }

  /**
   * As funções {@code SECURITY DEFINER} do papel dono rodam com os atributos dele. Sem o {@code
   * BYPASSRLS}, a RLS forçada esconde as linhas dos tenants sem erro, e a fila e a âncora parecem
   * vazias. Nenhuma migração repõe o atributo num banco já migrado.
   *
   * <p>O papel dono ausente só recusa se a lista pede dele um atributo desses. Os outros passam:
   * sem o papel não há objeto dele no banco, e a falta aparece no primeiro uso.
   *
   * <p>A falta do {@code LOGIN} passa: ela só impede de conectar com o papel dono, o que nenhum
   * processo faz. A migração o assume com {@code SET ROLE}, que não pede {@code LOGIN}.
   */
  private static void requireTheNeededAttributes(
      String owner, ConnectionRole.@Nullable Power actual) {
    SortedSet<String> missing = new TreeSet<>(ExpectedRoleMemberships.attributesOf(owner));
    missing.remove("LOGIN");
    if (actual != null) {
      missing.removeAll(actual.attributes());
    } else if (!missing.isEmpty()) {
      throw new DatabaseRoleRefusedException(
          "owner role "
              + owner
              + " does not exist. Check the address of the database and apply its migrations"
              + " before starting again.");
    }
    if (!missing.isEmpty()) {
      throw new DatabaseRoleRefusedException(
          "owner role "
              + owner
              + " lacks the attribute "
              + String.join(", ", missing)
              + ". Add it with ALTER ROLE and start again.");
    }
  }

  private static void requireNothingExtra(String kind, String role, ConnectionRole.Power actual) {
    String memberOf = extra(actual.memberOf(), ExpectedRoleMemberships.of(role));
    if (!memberOf.isEmpty()) {
      throw new DatabaseRoleRefusedException(
          kind + role + " is a member of " + memberOf + ". Revoke the membership and start again.");
    }
    String attributes = extra(actual.attributes(), ExpectedRoleMemberships.attributesOf(role));
    if (!attributes.isEmpty()) {
      throw new DatabaseRoleRefusedException(
          kind
              + role
              + " has the attribute "
              + attributes
              + ". Remove it with ALTER ROLE and start again.");
    }
  }

  private static String extra(SortedSet<String> actual, Set<String> expected) {
    SortedSet<String> extra = new TreeSet<>(actual);
    extra.removeAll(expected);
    return String.join(", ", extra);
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
