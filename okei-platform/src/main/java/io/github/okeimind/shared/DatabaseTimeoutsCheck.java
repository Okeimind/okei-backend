package io.github.okeimind.shared;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.env.Environment;

/**
 * Na subida, confere os prazos de cada pool do processo: o de {@code spring.datasource} e os dos
 * beans que implementam {@link OwnsRuntimePool}. Recusa o pool sem prazo para abrir o TCP, para o
 * login ou para a resposta do servidor, porque um banco que para de responder prenderia a thread; o
 * papel sem {@code statement_timeout} no servidor; e o prazo de resposta que não passa dele, porque
 * o cliente desistiria de uma consulta que o servidor ainda aceita. Recusa também o pool sem prazo
 * declarado para validar a conexão parada, ou com ele maior que a espera por conexão, porque os
 * dois se somam; e o pool que não é do HikariCP, em que os prazos não têm onde ser lidos.
 *
 * <p>Do lado do cliente vale o que o driver vai usar: o parâmetro da URL vence a propriedade. Do
 * lado do servidor vale o que uma conexão do pool recebe, com as opções dela.
 *
 * <p>No modo local, o banco fora do ar e a conexão com papel fora da lista de runtime só geram um
 * aviso no log, como na {@link DatabaseRoleStartupCheck}. Os prazos do cliente valem também ali.
 *
 * <p>Roda depois de todos os beans criados, porque no modo local a própria subida aplica as
 * migrações que gravam o {@code statement_timeout} de cada papel.
 */
public final class DatabaseTimeoutsCheck implements SmartInitializingSingleton {

  private static final Logger LOG = LoggerFactory.getLogger(DatabaseTimeoutsCheck.class);

  /** O valor vem com a unidade ({@code 150ms}, {@code 1min}) e sai em milissegundos; zero é sem. */
  private static final String STATEMENT_TIMEOUT =
      """
      SELECT current_user,
             (extract(epoch FROM current_setting('statement_timeout')::interval) * 1000)::bigint
      """;

  private static final long LIBRARY_VALIDATION_MILLIS = new HikariConfig().getValidationTimeout();

  private static final String UNCHECKED = "the timeouts of the {} pool were not checked: {}";

  private final ListableBeanFactory beans;
  private final Environment environment;

  public DatabaseTimeoutsCheck(ListableBeanFactory beans, Environment environment) {
    this.beans = Objects.requireNonNull(beans, "beans");
    this.environment = Objects.requireNonNull(environment, "environment");
  }

  @Override
  public void afterSingletonsInstantiated() {
    boolean localMode = LocalEnvironmentGuard.isLocalMode(environment);
    pools(localMode).forEach(pool -> check(pool, localMode));
  }

  private List<RuntimePool> pools(boolean localMode) {
    List<RuntimePool> pools = new ArrayList<>();
    for (DataSource main : beans.getBeansOfType(DataSource.class).values()) {
      HikariDataSource hikari = DatabaseRoleStartupCheck.hikariOf(main);
      if (hikari != null) {
        pools.add(RuntimePool.main(hikari));
      } else if (localMode) {
        LOG.warn("Local mode: " + UNCHECKED, "main", "it is not a HikariCP pool");
      } else {
        throw new DatabaseTimeoutsRefusedException(
            "the timeouts of the main pool cannot be checked, because it is not a HikariCP pool."
                + " Remove spring.datasource.type.");
      }
    }
    beans
        .getBeansOfType(OwnsRuntimePool.class)
        .values()
        .forEach(owner -> owner.runtimePool().ifPresent(pools::add));
    return pools;
  }

  private void check(RuntimePool pool, boolean localMode) {
    long socketMillis = requireClientTimeouts(pool);
    requireValidationWithinTheWait(pool);
    String role;
    long statementMillis;
    try (Connection connection = DatabaseRoleStartupCheck.open(pool.pool());
        PreparedStatement statement = connection.prepareStatement(STATEMENT_TIMEOUT);
        ResultSet row = statement.executeQuery()) {
      if (!row.next()) {
        throw new SQLException("no statement_timeout");
      }
      role = row.getString(1);
      statementMillis = Long.parseLong(row.getString(2));
    } catch (SQLException | RuntimeException failure) {
      String reason = DatabaseRoleStartupCheck.sqlState(failure);
      if (localMode) {
        LOG.warn("Local mode: " + UNCHECKED, pool.name(), reason);
        return;
      }
      throw new DatabaseTimeoutsRefusedException(
          "the statement_timeout of the "
              + pool.name()
              + " pool could not be read ("
              + reason
              + ").");
    }
    if (localMode && !ExpectedRoleMemberships.runtimeRoles(pool.database()).contains(role)) {
      LOG.warn("Local mode: " + UNCHECKED, pool.name(), "its role is not a known runtime role");
      return;
    }
    if (statementMillis <= 0) {
      throw new DatabaseTimeoutsRefusedException(
          "the role of the "
              + pool.name()
              + " pool has no statement_timeout in the "
              + pool.database().title()
              + ". Apply the migrations and start again.");
    }
    if (socketMillis <= statementMillis) {
      throw new DatabaseTimeoutsRefusedException(
          pool.socketProperty()
              + " must be greater than the statement_timeout that the "
              + pool.name()
              + " pool gets from the server.");
    }
  }

  /** Devolve o prazo de resposta, em milissegundos. */
  private static long requireClientTimeouts(RuntimePool pool) {
    List<String> missing = new ArrayList<>();
    if (driverSeconds(pool.pool(), PoolTimeouts.CONNECT) <= 0) {
      missing.add(pool.connectProperty());
    }
    long socket = driverSeconds(pool.pool(), PoolTimeouts.SOCKET);
    if (socket <= 0) {
      missing.add(pool.socketProperty());
    }
    if (driverSeconds(pool.pool(), PoolTimeouts.LOGIN) <= 0) {
      missing.add(pool.loginProperty());
    }
    if (!missing.isEmpty()) {
      throw new DatabaseTimeoutsRefusedException(
          "the "
              + pool.name()
              + " pool waits without a limit for a database that stops answering. Set "
              + String.join(" and ", missing)
              + " above zero.");
    }
    return Math.multiplyExact(socket, 1000L);
  }

  /**
   * O pool sem a propriedade fica com o padrão do HikariCP, que não se distingue de um valor igual
   * escrito nela: por isso a propriedade também é procurada.
   */
  private void requireValidationWithinTheWait(RuntimePool pool) {
    long validation = pool.pool().getValidationTimeout();
    boolean declared =
        validation != LIBRARY_VALIDATION_MILLIS
            || environment.getProperty(pool.validationProperty()) != null;
    if (!declared) {
      throw new DatabaseTimeoutsRefusedException(
          "the "
              + pool.name()
              + " pool does not say how long it validates an idle connection. Set "
              + pool.validationProperty()
              + ".");
    }
    if (validation > pool.pool().getConnectionTimeout()) {
      throw new DatabaseTimeoutsRefusedException(
          pool.validationProperty()
              + " must not be greater than the time that the "
              + pool.name()
              + " pool waits for a connection.");
    }
  }

  /**
   * O prazo que o driver usa, ou zero sem um declarado no pool ou na URL. O padrão do driver não
   * conta como declarado.
   */
  private static long driverSeconds(HikariDataSource pool, String name) {
    Properties properties = pool.getDataSourceProperties();
    String url = pool.getJdbcUrl();
    boolean inUrl =
        url != null && Pattern.compile("[?&]" + Pattern.quote(name) + "=").matcher(url).find();
    if (!inUrl && !properties.containsKey(name)) {
      return 0;
    }
    String value = null;
    try {
      if (url != null) {
        value = effective(url, properties, name);
      }
    } catch (SQLException noDriver) {
      // Sem driver para a URL, a conexão da conferência falha logo depois, com a recusa dela.
    }
    if (value == null) {
      value = String.valueOf(properties.get(name));
    }
    return value.matches("[0-9]{1,9}") ? Long.parseLong(value) : 0;
  }

  private static @Nullable String effective(String url, Properties properties, String name)
      throws SQLException {
    for (DriverPropertyInfo info : DriverManager.getDriver(url).getPropertyInfo(url, properties)) {
      if (name.equals(info.name)) {
        return info.value;
      }
    }
    return null;
  }
}
