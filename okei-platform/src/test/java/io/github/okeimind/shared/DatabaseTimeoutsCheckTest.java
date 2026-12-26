package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

/**
 * A conferência dos prazos sobre um servidor de mentira ({@link RoleCatalogDriver}): os limites, o
 * que recusa, o que muda no modo local e o que a mensagem traz.
 */
class DatabaseTimeoutsCheckTest {

  private static final String DRIVER = "spring.datasource.hikari.data-source-properties.";
  private static final String VALIDATION = "spring.datasource.hikari.validation-timeout";
  private static final String KEYSTORE = "okei.keystore.datasource.";

  private final String canary = "canary" + UUID.randomUUID().toString().replace("-", "");
  private final MockEnvironment environment = new MockEnvironment();
  private final StaticListableBeanFactory beans = new StaticListableBeanFactory();
  private final ListAppender<ILoggingEvent> log = new ListAppender<>();

  @BeforeEach
  void outsideTheLocalMode() {
    environment.setActiveProfiles("worker");
    environment.setProperty("okei.environment", "production");
    log.start();
    logger().addAppender(log);
  }

  @AfterEach
  void stopListening() {
    logger().detachAppender(log);
  }

  // Limites

  @ParameterizedTest
  @CsvSource({"40, 39999", "31, 30000", "1, 150", "1, 999"})
  void socketTimeoutAboveTheStatementTimeoutStarts(String socket, String statementMillis) {
    main("app_worker", "statementTimeout=" + statementMillis, "2", socket, "3");

    assertThatCode(this::start).doesNotThrowAnyException();
    assertThat(log.list).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"30, 30000", "30, 30001", "1, 1000", "5, 30000"})
  void socketTimeoutThatDoesNotPassTheStatementTimeoutIsRefused(
      String socket, String statementMillis) {
    main("app_worker", "statementTimeout=" + statementMillis, "2", socket, "3");

    assertThat(refusal())
        .isEqualTo(
            DRIVER
                + "socketTimeout must be greater than the statement_timeout that the main pool gets"
                + " from the server.");
  }

  @Test
  void roleWithoutAStatementTimeoutIsRefused() {
    main("app_worker", "statementTimeout=0", "2", "40", "3");

    assertThat(refusal())
        .isEqualTo(
            "the role of the main pool has no statement_timeout in the main database. Apply the"
                + " migrations and start again.");
  }

  @ParameterizedTest
  @CsvSource(
      value = {
        "null, 40, 3, connectTimeout",
        "0, 40, 3, connectTimeout",
        "2, null, 3, socketTimeout",
        "2, 0, 3, socketTimeout",
        "2, 40, null, loginTimeout",
        "2, 40, 0, loginTimeout"
      },
      nullValues = "null")
  void poolWithoutOneOfTheClientTimeoutsIsRefused(
      @Nullable String connect, @Nullable String socket, @Nullable String login, String missing) {
    main("app_worker", "", connect, socket, login);

    assertThat(refusal())
        .isEqualTo(
            "the main pool waits without a limit for a database that stops answering. Set "
                + DRIVER
                + missing
                + " above zero.");
  }

  // O que o driver do PostgreSQL usa de verdade

  /** O endereço nem é procurado: a recusa vem antes da conexão. */
  @ParameterizedTest
  @ValueSource(strings = {"connectTimeout", "socketTimeout", "loginTimeout"})
  void parameterOfTheUrlWinsOverTheProperty(String name) {
    HikariDataSource pool = pool("app_worker", "2", "40", "3");
    pool.setJdbcUrl("jdbc:postgresql://127.0.0.1:1/" + canary + "?" + name + "=0");
    beans.addBean("dataSource", pool);

    assertThat(refusal()).endsWith("Set " + DRIVER + name + " above zero.");
  }

  /** O driver tem 10 s de padrão para o TCP, e isso não conta como declarado. */
  @Test
  void defaultOfTheDriverIsNotADeclaredTimeout() {
    HikariDataSource pool = pool("app_worker", null, "40", "3");
    pool.setJdbcUrl("jdbc:postgresql://127.0.0.1:1/" + canary);
    beans.addBean("dataSource", pool);

    assertThat(refusal()).endsWith("Set " + DRIVER + "connectTimeout above zero.");
  }

  // Todos os pools do processo, cada um com o próprio papel

  @Test
  void everyPoolIsComparedWithTheStatementTimeoutOfItsOwnRole() {
    main("app_worker", "statementTimeout=30000", "5", "40", "6");
    keystore("statementTimeout=3000", new PoolTimeouts(seconds(2), seconds(5), seconds(3)));

    assertThatCode(this::start).doesNotThrowAnyException();
  }

  @Test
  void poolAfterTheFirstIsCheckedToo() {
    main("app_worker", "statementTimeout=3000", "5", "40", "6");
    keystore("statementTimeout=30000", new PoolTimeouts(seconds(2), seconds(5), seconds(3)));

    assertThat(refusal())
        .startsWith(KEYSTORE + "socket-timeout must be greater than the statement_timeout");
  }

  @Test
  void poolOutsideTheDataSourceNamesItsOwnProperties() {
    keystore("", new PoolTimeouts(Duration.ZERO, seconds(5), Duration.ZERO));

    assertThat(refusal())
        .isEqualTo(
            "the keystore pool waits without a limit for a database that stops answering. Set "
                + KEYSTORE
                + "connect-timeout and "
                + KEYSTORE
                + "login-timeout above zero.");
  }

  @Test
  void ownerWithoutAPoolIsSkipped() {
    beans.addBean("owner", (OwnsRuntimePool) Optional::empty);

    assertThatCode(this::start).doesNotThrowAnyException();
  }

  /** O padrão do HikariCP cabe numa espera longa, e mesmo assim precisa ser declarado. */
  @Test
  void validationLeftAtTheLibraryDefaultIsRefused() {
    HikariDataSource pool = pool("app_worker", "5", "40", "6");
    pool.setJdbcUrl(RoleCatalogDriver.PREFIX + canary);
    pool.setConnectionTimeout(10_000);
    pool.setValidationTimeout(5_000);
    beans.addBean("dataSource", pool);

    assertThat(refusal())
        .isEqualTo(
            "the main pool does not say how long it validates an idle connection. Set "
                + VALIDATION
                + ".");

    environment.setProperty(VALIDATION, "5000");
    assertThatCode(this::start).doesNotThrowAnyException();
  }

  /** As duas esperas se somam. No limitador elas são iguais, no piso do HikariCP. */
  @ParameterizedTest
  @CsvSource({"250, 250, true", "2000, 1000, true", "2000, 2000, true", "2000, 2001, false"})
  void validationUpToTheWaitStarts(long wait, long validation, boolean starts) {
    HikariDataSource pool = pool("app_worker", "5", "40", "6");
    pool.setJdbcUrl(RoleCatalogDriver.PREFIX + canary);
    pool.setConnectionTimeout(wait);
    pool.setValidationTimeout(validation);
    beans.addBean("dataSource", pool);

    if (starts) {
      assertThatCode(this::start).doesNotThrowAnyException();
    } else {
      assertThat(refusal())
          .isEqualTo(
              VALIDATION
                  + " must not be greater than the time that the main pool waits for a"
                  + " connection.");
    }
  }

  /** Os prazos de outro pool não têm onde ser lidos, e passar calado seria subir sem prazo. */
  @Test
  void dataSourceThatIsNotAHikariPoolIsRefused() {
    beans.addBean("dataSource", new DriverManagerDataSource(RoleCatalogDriver.PREFIX + canary));

    assertThat(refusal())
        .isEqualTo(
            "the timeouts of the main pool cannot be checked, because it is not a HikariCP pool."
                + " Remove spring.datasource.type.");
  }

  // Banco fora do ar e modo local

  @Test
  void localModeOnlyWarnsAboutADataSourceThatIsNotAHikariPool() {
    localMode();
    beans.addBean("dataSource", new DriverManagerDataSource(RoleCatalogDriver.PREFIX + canary));

    start();

    assertWarning(
        "Local mode: the timeouts of the main pool were not checked: it is not a HikariCP pool");
  }

  @ParameterizedTest
  @CsvSource({
    "connect=refused, SQLSTATE 08001",
    "query=refused, SQLSTATE 42501",
    "query=broken, no SQLSTATE"
  })
  void databaseThatCannotBeReadIsRefused(String catalog, String reason) {
    main("app_worker", catalog, "5", "40", "6");

    assertThat(refusal())
        .isEqualTo("the statement_timeout of the main pool could not be read (" + reason + ").");
  }

  @Test
  void localModeOnlyWarnsAboutADatabaseThatIsDown() {
    localMode();
    main("app_worker", "connect=refused", "5", "40", "6");

    start();

    assertWarning("Local mode: the timeouts of the main pool were not checked: SQLSTATE 08001");
  }

  @Test
  void localModeOnlyWarnsAboutARoleOutsideTheList() {
    localMode();
    main("someone", "statementTimeout=0", "5", "40", "6");

    start();

    assertWarning(
        "Local mode: the timeouts of the main pool were not checked: its role is not a known"
            + " runtime role");
  }

  @Test
  void localModeStillRefusesARuntimeRoleWithoutAStatementTimeout() {
    localMode();
    main("app_worker", "statementTimeout=0", "5", "40", "6");

    assertThat(refusal()).startsWith("the role of the main pool has no statement_timeout");
  }

  @Test
  void localModeStillRefusesAPoolWithoutTimeouts() {
    localMode();
    main("someone", "connect=refused", "5", null, "6");

    assertThat(refusal()).endsWith("Set " + DRIVER + "socketTimeout above zero.");
  }

  // Prazo de conexão das migrações

  @Test
  void migrationsWithoutAConnectTimeoutAreRefused() {
    assertThat(
            catchThrowable(() -> PoolTimeouts.forMigrations("okei.some.property", Duration.ZERO)))
        .isInstanceOf(DatabaseTimeoutsRefusedException.class)
        .hasMessage("Refusing to start: okei.some.property must be greater than zero.");
  }

  /** O driver conta segundos inteiros, e meio segundo cortado viraria espera sem fim. */
  @ParameterizedTest
  @CsvSource({"PT0.5S, 1", "PT1S, 1", "PT1.001S, 2", "PT0S, 0", "PT-1S, 0"})
  void fractionOfASecondRoundsUp(Duration value, String expected) {
    HikariDataSource pool = new HikariDataSource();

    new PoolTimeouts(value, value, value).applyTo(pool);

    assertThat(pool.getDataSourceProperties())
        .containsEntry("connectTimeout", expected)
        .containsEntry("socketTimeout", expected)
        .containsEntry("loginTimeout", expected)
        .containsEntry("tcpKeepAlive", "true");
  }

  private static Duration seconds(int value) {
    return Duration.ofSeconds(value);
  }

  private void localMode() {
    environment.addActiveProfile("local");
    environment.setProperty("okei.environment", "local");
  }

  private void main(
      String role,
      String catalog,
      @Nullable String connect,
      @Nullable String socket,
      @Nullable String login) {
    HikariDataSource pool = pool(role, connect, socket, login);
    pool.setJdbcUrl(RoleCatalogDriver.PREFIX + canary + "?" + catalog);
    beans.addBean("dataSource", pool);
  }

  private void keystore(String catalog, PoolTimeouts timeouts) {
    HikariDataSource pool = pool("ks_app", null, null, null);
    pool.setJdbcUrl(RoleCatalogDriver.PREFIX + canary + "?" + catalog);
    timeouts.applyTo(pool);
    RuntimePool named = RuntimePool.of("keystore", RoleDatabase.KEYSTORE, KEYSTORE, pool);
    beans.addBean("keystore", (OwnsRuntimePool) () -> Optional.of(named));
  }

  private HikariDataSource pool(
      String role, @Nullable String connect, @Nullable String socket, @Nullable String login) {
    HikariDataSource pool = new HikariDataSource();
    pool.setConnectionTimeout(2_000);
    pool.setValidationTimeout(1_000);
    pool.setUsername(role);
    pool.setPassword("password-" + canary);
    declare(pool, "connectTimeout", connect);
    declare(pool, "socketTimeout", socket);
    declare(pool, "loginTimeout", login);
    return pool;
  }

  private static void declare(HikariDataSource pool, String name, @Nullable String value) {
    if (value != null) {
      pool.addDataSourceProperty(name, value);
    }
  }

  private void start() {
    new DatabaseTimeoutsCheck(beans, environment).afterSingletonsInstantiated();
  }

  /** A mensagem, que não traz endereço, senha nem número. */
  private String refusal() {
    Throwable failure = catchThrowable(this::start);
    assertThat(failure).isInstanceOf(DatabaseTimeoutsRefusedException.class).hasNoCause();
    assertThat(failure.getSuppressed()).isEmpty();
    String message = failure.getMessage();
    assertThat(message).startsWith("Refusing to start: ").doesNotContain(canary);
    assertThat(message.replaceAll("SQLSTATE [0-9A-Z]{5}", "")).doesNotContainPattern("[0-9]");
    return message.substring("Refusing to start: ".length());
  }

  private void assertWarning(String expected) {
    assertThat(log.list)
        .singleElement()
        .satisfies(event -> {
          assertThat(event.getLevel()).isEqualTo(Level.WARN);
          assertThat(event.getFormattedMessage()).isEqualTo(expected);
          assertThat(event.getThrowableProxy()).isNull();
        });
  }

  private static Logger logger() {
    return (Logger) LoggerFactory.getLogger(DatabaseTimeoutsCheck.class);
  }
}
