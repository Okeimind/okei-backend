package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.zaxxer.hikari.HikariCredentialsProvider;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.util.Credentials;
import io.github.okeimind.DatabaseRoleStartupConfiguration;
import io.github.okeimind.OkeiApplication;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

/**
 * A conferência do papel de conexão sobre um catálogo de mentira ({@link RoleCatalogDriver}): o que
 * recusa, o que passa, o que muda no modo local e o que a mensagem e o log trazem. Os papéis reais
 * no PostgreSQL ficam no {@code RoleMembershipStartupIT}.
 */
class RoleMembershipStartupTest {

  private static final String MAIN_ADMIN = "okei_admin";
  private static final String KEYSTORE_ADMIN = "okei_keystore_admin";

  private final String canary = "canary" + UUID.randomUUID().toString().replace("-", "");
  private final ListAppender<ILoggingEvent> log = new ListAppender<>();

  /** Conexões de um processo e o ambiente dele. O padrão é fora do modo local. */
  private final class Process {
    private final MockEnvironment environment = new MockEnvironment();
    private final StaticListableBeanFactory beans = new StaticListableBeanFactory();

    Process(String profile) {
      environment.setActiveProfiles(profile);
      environment.setProperty("okei.environment", "production");
      environment.setProperty("okei.database.migration-role", MAIN_ADMIN);
      environment.setProperty("okei.keystore.migration-role", KEYSTORE_ADMIN);
    }

    Process local() {
      environment.addActiveProfile("local");
      return with("okei.environment", "local");
    }

    Process with(String property, String value) {
      environment.setProperty(property, value);
      return this;
    }

    Process without(String property) {
      return with(property, "");
    }

    Process main(String role, String catalog) {
      return connection("spring.datasource.", role, catalog);
    }

    Process keystore(String role, String catalog) {
      return connection("okei.keystore.datasource.", role, catalog);
    }

    Process maintenance(String role, String catalog) {
      return connection("okei.keystore.maintenance.", role, catalog);
    }

    private Process connection(String prefix, String role, String catalog) {
      return with(prefix + "url", RoleCatalogDriver.PREFIX + canary + "?" + catalog)
          .with(prefix + "username", role)
          .with(prefix + "password", "password-" + canary);
    }

    void start() {
      new DatabaseRoleStartupCheck(beans, environment).afterSingletonsInstantiated();
    }

    String refusal() {
      Throwable failure = catchThrowable(this::start);
      assertThat(failure).isInstanceOf(DatabaseRoleRefusedException.class).hasNoCause();
      assertThat(failure.getSuppressed()).isEmpty();
      assertThat(failure.getMessage()).startsWith("Refusing to start: ").doesNotContain(canary);
      return failure.getMessage().substring("Refusing to start: ".length());
    }
  }

  @BeforeEach
  void listen() {
    log.start();
    logger().addAppender(log);
  }

  @AfterEach
  void stopListening() {
    logger().detachAppender(log);
  }

  private static Logger logger() {
    return (Logger) LoggerFactory.getLogger(DatabaseRoleStartupCheck.class);
  }

  // Filiação do papel de conexão

  @ParameterizedTest
  @CsvSource({
    "api, app_api",
    "worker, app_worker",
    "seal, app_seal",
    "validator, app_validator",
    "ops, app_ops"
  })
  void roleWithNothingExtraStartsAndOneExtraMembershipDoesNot(String profile, String role) {
    assertThatCode(() -> new Process(profile).main(role, "").start()).doesNotThrowAnyException();

    assertThat(new Process(profile).main(role, "memberOf=some_role").refusal())
        .isEqualTo(
            "role " + role + " is a member of some_role. Revoke the membership and start again.");
    assertThat(log.list).isEmpty();
  }

  /** O papel no meio do caminho até o administrador já é uma filiação a mais. */
  @ParameterizedTest
  @ValueSource(strings = {"okei_admin", "group_of_the_administrator"})
  void runtimeRoleThatReachesTheAdministratorIsRefused(String granted) {
    assertThat(
            new Process("api")
                .main("app_api", "memberOf=" + granted + "&member=app_migrator/okei_admin")
                .refusal())
        .startsWith("role app_api is a member of " + granted + ".");
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal"})
  void keystoreRoleIsCheckedInTheProfilesThatHaveTheKeystore(String profile) {
    assertThatCode(() -> new Process(profile).keystore("ks_app", "").start())
        .doesNotThrowAnyException();

    assertThat(new Process(profile).keystore("ks_app", "memberOf=ks_migrator").refusal())
        .startsWith("role ks_app is a member of ks_migrator.");
  }

  @Test
  void maintenanceRoleMayOnlyHaveTheCheckpointRole() {
    assertThatCode(() ->
            new Process("worker").maintenance("ks_maintainer", "memberOf=pg_checkpoint").start())
        .doesNotThrowAnyException();

    assertThat(
            new Process("worker")
                .maintenance("ks_maintainer", "memberOf=pg_checkpoint&memberOf=pg_monitor")
                .refusal())
        .startsWith("role ks_maintainer is a member of pg_monitor.");
  }

  /** Sem URL própria, a reescrita usa a do keystore. */
  @Test
  void maintenanceUsesTheKeystoreAddressWhenItHasNone() {
    Process worker =
        new Process("worker")
            .keystore("ks_app", "attribute=CREATEDB")
            .with("okei.keystore.maintenance.username", "ks_maintainer");

    assertThat(worker.refusal()).startsWith("role ks_app has the attribute CREATEDB.");
    worker.with("okei.keystore.datasource.username", "ks_maintainer");
    assertThat(worker.refusal()).startsWith("role ks_maintainer has the attribute CREATEDB.");
  }

  /** O validator não tem keystore, e só o worker tem a reescrita. */
  @Test
  void processOnlyLooksAtItsOwnConnections() {
    assertThatCode(
            () -> {
              new Process("validator")
                  .main("app_validator", "")
                  .keystore("ks_app", "memberOf=ks_migrator")
                  .start();
              new Process("api")
                  .keystore("ks_app", "")
                  .maintenance("ks_maintainer", "memberOf=pg_monitor")
                  .start();
            })
        .doesNotThrowAnyException();
  }

  /** O pool pode ter credencial diferente da propriedade comum. Vale a do pool. */
  @Test
  void credentialsOfThePoolWinOverTheProperties() {
    Process worker = new Process("worker").main("app_worker", "");
    try (HikariDataSource pool = pool("app_ops", "memberOf=app_migrator")) {
      worker.beans.addBean("dataSource", pool);

      assertThat(worker.refusal()).startsWith("role app_ops is a member of app_migrator.");
    }
  }

  private HikariDataSource pool(String user, String catalog) {
    HikariDataSource pool = new HikariDataSource();
    pool.setJdbcUrl(RoleCatalogDriver.PREFIX + canary + "?" + catalog);
    pool.setUsername(user);
    pool.setPassword("password-" + canary);
    return pool;
  }

  /** O pool ignoraria a URL ou o usuário que a conferência lê. */
  @Test
  void poolWithAnotherSourceOfConnectionsOrCredentialsIsRefused() {
    String refusal =
        "spring.datasource.hikari.data-source-class-name and"
            + " spring.datasource.hikari.credentials-provider-class-name are not supported";
    try (HikariDataSource byClass = pool("app_worker", "");
        HikariDataSource byProvider = pool("app_worker", "")) {
      byClass.setDataSourceClassName("org.postgresql.ds.PGSimpleDataSource");
      byProvider.setCredentialsProviderClassName(AdministratorCredentials.class.getName());

      for (HikariDataSource pool : List.of(byClass, byProvider)) {
        Process worker = new Process("worker");
        worker.beans.addBean("dataSource", pool);
        assertThat(worker.refusal()).startsWith(refusal);
        assertThat(worker.local().refusal()).startsWith(refusal);
      }
    }
  }

  /** O usuário vai nas propriedades da fonte de dados, e o {@code username} segue o esperado. */
  @Test
  void poolOfTheApiWithAnotherUserInItsDataSourceClassIsRefused() {
    try (HikariDataSource pool = pool("app_api", "")) {
      pool.setDataSourceClassName("org.postgresql.ds.PGSimpleDataSource");
      pool.addDataSourceProperty("user", "okei_admin");
      Process api = new Process("api").main("app_api", "");
      api.beans.addBean("dataSource", pool);

      assertThat(api.refusal()).startsWith("spring.datasource.hikari.data-source-class-name and");
      assertThat(api.local().refusal())
          .startsWith("spring.datasource.hikari.data-source-class-name and");
    }
  }

  /** O usuário do pool sai daqui, e não do {@code username} dele. */
  public static final class AdministratorCredentials implements HikariCredentialsProvider {
    @Override
    public Credentials getCredentials() {
      return Credentials.of("okei_admin", "");
    }
  }

  // Conexão do limitador do api

  /** O limitador conecta com as propriedades comuns, e a conferência lê o papel do pool. */
  @Test
  void limiterWithAnotherUserThanThePoolIsRefusedNamingBoth() {
    try (HikariDataSource pool = pool("app_api", "")) {
      Process api = new Process("api").main("okei_admin", "");
      api.beans.addBean("dataSource", pool);

      assertThat(api.refusal())
          .isEqualTo(
              "the rate limiter connects to the main database as okei_admin and the connection pool"
                  + " as app_api. Use the same user in spring.datasource.username and"
                  + " spring.datasource.hikari.username.");
      assertThat(api.local().refusal()).startsWith("the rate limiter connects");

      assertThatCode(api.main("app_api", "")::start).doesNotThrowAnyException();
    }
  }

  /** O driver do PostgreSQL aceita {@code user} na URL, e ele vence o usuário da propriedade. */
  @Test
  void limiterWithAnotherAddressThanThePoolIsRefusedWithoutTellingIt() {
    try (HikariDataSource pool = pool("app_api", "")) {
      Process api = new Process("api").main("app_api", "user=okei_admin");
      api.beans.addBean("dataSource", pool);

      assertThat(api.refusal())
          .isEqualTo(
              "the rate limiter and the connection pool of the main database have different"
                  + " addresses. Use the same one in spring.datasource.url and"
                  + " spring.datasource.hikari.jdbc-url.");
    }
  }

  // Sessão de um papel que age como outro

  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal", "validator", "ops"})
  void sessionOfAnotherRoleInTheMainDatabaseIsRefusedNamingBoth(String profile) {
    Process process = new Process(profile).main("okei_admin", "role=app_api");

    String refusal =
        "the connection to the main database acts as app_api but its session belongs to"
            + " okei_admin. Connect with the runtime role of the process, without changing the"
            + " role of the session.";
    assertThat(process.refusal()).isEqualTo(refusal);
    assertThat(process.local().refusal()).isEqualTo(refusal);
  }

  @Test
  void sessionOfAnotherRoleInTheKeystoreIsRefused() {
    for (String profile : List.of("api", "worker", "seal")) {
      assertThat(new Process(profile).keystore("okei_keystore_admin", "role=ks_app").refusal())
          .startsWith(
              "the connection to the keystore acts as ks_app but its session belongs to"
                  + " okei_keystore_admin.");
    }
    assertThat(
            new Process("worker")
                .maintenance("okei_keystore_admin", "role=ks_maintainer&memberOf=pg_checkpoint")
                .refusal())
        .startsWith("the connection to the keystore acts as ks_maintainer but its session");
  }

  /**
   * O comando inicial do pool roda em toda conexão dele, e a conferência o roda na sua. A troca da
   * sessão inteira deixa o {@code session_user} igual ao papel.
   */
  @ParameterizedTest
  @ValueSource(strings = {"SET ROLE app_worker", "SET SESSION AUTHORIZATION app_worker"})
  void roleChangedByTheInitialCommandOfThePoolIsRefused(String command) {
    try (HikariDataSource pool = pool("okei_admin", "")) {
      Process worker = new Process("worker");
      worker.beans.addBean("dataSource", pool);
      pool.setConnectionInitSql(command);

      String refusal =
          "the connection to the main database acts as app_worker but its session belongs to"
              + " okei_admin.";
      assertThat(worker.refusal()).startsWith(refusal);
      assertThat(worker.local().refusal()).startsWith(refusal);
    }
  }

  // Atributos

  @ParameterizedTest
  @ValueSource(strings = {"SUPERUSER", "BYPASSRLS", "REPLICATION", "CREATEROLE", "CREATEDB"})
  void attributeThatWidensPowerIsRefused(String attribute) {
    assertThat(new Process("api").main("app_api", "attribute=" + attribute).refusal())
        .isEqualTo(
            "role app_api has the attribute "
                + attribute
                + ". Remove it with ALTER ROLE and start again.");
  }

  // Papel fora da lista

  @ParameterizedTest
  @ValueSource(strings = {"okei_admin", "postgres", "another_role", "app_migrator", "ks_app"})
  void roleThatIsNotOfRuntimeIsRefusedByNameOutsideTheLocalMode(String role) {
    assertThat(new Process("api").main(role, "").refusal())
        .isEqualTo(
            "role "
                + role
                + " is not a known runtime role of the main database."
                + " Connect with the runtime role of the process.");
  }

  // Atributos e filiações dos papéis donos

  @ParameterizedTest
  @CsvSource({
    "app_queue, LOGIN",
    "app_bootstrap, LOGIN",
    "app_queue, BYPASSRLS",
    "app_migrator, SUPERUSER",
    "app_bootstrap, CREATEROLE"
  })
  void extraAttributeOfAnOwnerRoleIsRefused(String owner, String attribute) {
    assertThat(
            new Process("api")
                .main("app_api", "ownerAttribute=" + owner + "/" + attribute)
                .refusal())
        .isEqualTo(
            "owner role "
                + owner
                + " has the attribute "
                + attribute
                + ". Remove it with ALTER ROLE and start again.");
  }

  @Test
  void membershipOfAnOwnerRoleIsRefused() {
    assertThat(
            new Process("validator")
                .main("app_validator", "ownerMemberOf=app_queue/pg_write_all_data")
                .refusal())
        .isEqualTo(
            "owner role app_queue is a member of pg_write_all_data."
                + " Revoke the membership and start again.");
    assertThat(
            new Process("seal")
                .keystore("ks_app", "ownerMemberOf=ks_migrator/pg_monitor")
                .refusal())
        .startsWith("owner role ks_migrator is a member of pg_monitor.");
    assertThat(
            new Process("seal")
                .local()
                .keystore("ks_app", "ownerAttribute=ks_migrator/CREATEDB")
                .refusal())
        .startsWith("owner role ks_migrator has the attribute CREATEDB.");
  }

  /**
   * O que a lista prevê: os dois donos que conectam e o que ignora a RLS. O catálogo de mentira já
   * os traz assim.
   */
  @Test
  void ownerRolesWithTheAttributesOfTheListStart() {
    assertThatCode(() ->
            new Process("api")
                .main("app_api", "attribute=LOGIN")
                .keystore("ks_app", "attribute=LOGIN")
                .start())
        .doesNotThrowAnyException();
  }

  /** Sem o atributo, as funções que leem todos os tenants devolvem vazio, sem erro. */
  @Test
  void bootstrapOwnerWithoutTheAttributeThatIgnoresTheRlsIsRefused() {
    for (String role : List.of("api/app_api", "worker/app_worker", "ops/app_ops")) {
      String[] process = role.split("/");
      Process started =
          new Process(process[0]).main(process[1], "ownerWithout=app_bootstrap/BYPASSRLS");

      assertThat(started.refusal())
          .isEqualTo(
              "owner role app_bootstrap lacks the attribute BYPASSRLS."
                  + " Add it with ALTER ROLE and start again.");
      assertThat(started.local().refusal()).startsWith("owner role app_bootstrap lacks");
    }
  }

  /** O {@code ALTER ROLE} não serve para um papel que não existe. */
  @Test
  void bootstrapOwnerThatDoesNotExistIsRefusedWithItsOwnMessage() {
    Process worker = new Process("worker").main("app_worker", "ownerAbsent=app_bootstrap");

    assertThat(worker.refusal())
        .isEqualTo(
            "owner role app_bootstrap does not exist. Check the address of the database and apply"
                + " its migrations before starting again.");
    assertThat(worker.local().refusal()).startsWith("owner role app_bootstrap does not exist");
  }

  /** Só o papel dono de que a lista pede um atributo além do {@code LOGIN} precisa existir. */
  @Test
  void otherOwnerRolesThatDoNotExistStart() {
    assertThatCode(() ->
            new Process("api")
                .main("app_api", "ownerAbsent=app_migrator&ownerAbsent=app_queue")
                .keystore("ks_app", "ownerAbsent=ks_migrator")
                .start())
        .doesNotThrowAnyException();
  }

  /** Nenhum processo conecta com um papel dono, e a migração o assume sem {@code LOGIN}. */
  @Test
  void ownerRoleThatCannotLogInStarts() {
    assertThatCode(() ->
            new Process("api")
                .main("app_api", "ownerWithout=app_migrator/LOGIN")
                .keystore("ks_app", "ownerWithout=ks_migrator/LOGIN")
                .start())
        .doesNotThrowAnyException();
  }

  // Membros dos papéis donos

  @ParameterizedTest
  @CsvSource({"app_migrator, app_worker", "app_bootstrap, app_queue", "app_queue, intruder"})
  void memberOfAnOwnerRoleOtherThanTheAdministratorIsRefused(String owner, String member) {
    assertThat(
            new Process("api")
                .main("app_api", "member=" + owner + "/okei_admin&member=" + owner + "/" + member)
                .refusal())
        .isEqualTo(
            "owner role "
                + owner
                + " has the member "
                + member
                + ". Only the role named in okei.database.migration-role may be a member of it."
                + " Revoke the membership and start again.");
  }

  @Test
  void administratorOfEachDatabaseMayBeAMemberOfTheOwnerRoles() {
    assertThatCode(() ->
            new Process("api")
                .main(
                    "app_api",
                    "member=app_migrator/okei_admin&member=app_bootstrap/okei_admin"
                        + "&member=app_queue/okei_admin")
                .keystore("ks_app", "member=ks_migrator/okei_keystore_admin")
                .start())
        .doesNotThrowAnyException();

    assertThat(new Process("api").keystore("ks_app", "member=ks_migrator/okei_admin").refusal())
        .startsWith("owner role ks_migrator has the member okei_admin.")
        .contains("okei.keystore.migration-role")
        .doesNotContain(KEYSTORE_ADMIN);
  }

  /** A propriedade com o nome de um papel de runtime não o autoriza. */
  @Test
  void runtimeRoleInTheAdministratorPropertyIsStillRefused() {
    assertThat(
            new Process("api")
                .main("app_api", "member=app_migrator/app_worker")
                .with("okei.database.migration-role", "app_worker")
                .refusal())
        .startsWith("owner role app_migrator has the member app_worker.");
  }

  @Test
  void administratorPropertyOfEachDatabaseIsRequiredOutsideTheLocalMode() {
    assertThat(
            new Process("api")
                .main("app_api", "")
                .without("okei.database.migration-role")
                .refusal())
        .startsWith("okei.database.migration-role is required outside the local mode.");
    assertThat(
            new Process("seal")
                .keystore("ks_app", "")
                .without("okei.keystore.migration-role")
                .refusal())
        .startsWith("okei.keystore.migration-role is required outside the local mode.");
  }

  @Test
  void processWithoutADatabaseNeedsNoProperty() {
    assertThatCode(() ->
            new Process("validator")
                .without("okei.database.migration-role")
                .without("okei.keystore.migration-role")
                .start())
        .doesNotThrowAnyException();
  }

  // Modo local

  @Test
  void localModeStillRefusesWhatIsExtraInARoleOfTheList() {
    assertThat(
            new Process("validator")
                .local()
                .main("app_validator", "memberOf=app_migrator")
                .refusal())
        .startsWith("role app_validator is a member of app_migrator.");
    assertThat(
            new Process("validator").local().main("app_validator", "attribute=BYPASSRLS").refusal())
        .startsWith("role app_validator has the attribute BYPASSRLS.");
    assertThat(
            new Process("validator")
                .local()
                .main("app_validator", "member=app_queue/app_worker")
                .refusal())
        .startsWith("owner role app_queue has the member app_worker.");
  }

  @Test
  void localModeOnlyWarnsAboutARoleOutsideTheList() {
    new Process("api").local().main("okei_admin", "attribute=SUPERUSER").start();

    assertWarning(
        "Local mode: the connection role of the main database is not a known runtime role; its"
            + " memberships and attributes were not checked.");
  }

  @Test
  void localModeWithoutThePropertyAcceptsOneMemberAndNotTwo() {
    Process one =
        new Process("api")
            .local()
            .without("okei.database.migration-role")
            .main("app_api", "member=app_migrator/test");
    assertThatCode(one::start).doesNotThrowAnyException();

    Process two = one.main("app_api", "member=app_migrator/test&member=app_migrator/intruder");
    assertThat(two.refusal()).startsWith("owner role app_migrator has the member intruder, test.");
  }

  /** O perfil sozinho, ou o ambiente sozinho, não é o modo local. */
  @Test
  void partOfTheLocalModeIsNotTheLocalMode() {
    assertThat(
            new Process("api").with("okei.environment", "local").main("okei_admin", "").refusal())
        .startsWith("role okei_admin is not a known runtime role");
    assertThat(
            new Process("api")
                .local()
                .with("okei.environment", "production")
                .main("okei_admin", "")
                .refusal())
        .startsWith("role okei_admin is not a known runtime role");
  }

  // Banco fora do ar

  @ParameterizedTest
  @CsvSource({"connect=refused, 08001", "query=refused, 42501"})
  void databaseThatDoesNotAnswerIsRefusedWithoutValues(String failure, String state) {
    assertThat(new Process("api").main("app_api", failure).refusal())
        .isEqualTo(
            "the connection role of the main database could not be checked (SQLSTATE "
                + state
                + ").");
    assertThat(new Process("api").keystore("ks_app", failure).refusal())
        .isEqualTo(
            "the connection role of the keystore could not be checked (SQLSTATE " + state + ").");
    assertThat(log.list).isEmpty();
  }

  /** O catálogo sem a linha do papel não diz que ele está em ordem. */
  @Test
  void roleWithoutARowInTheCatalogIsRefused() {
    assertThat(new Process("api").main("app_api", "catalog=empty").refusal())
        .isEqualTo("the connection role of the main database could not be checked (no SQLSTATE).");
  }

  /** Cada fonte da identidade conta sozinha. */
  @Test
  void sessionUserThatDiffersAloneIsRefused() {
    assertThat(new Process("api").main("app_api", "session=okei_admin").refusal())
        .startsWith(
            "the connection to the main database acts as app_api but its session belongs to"
                + " okei_admin.");
  }

  @Test
  void sessionThatDoesNotFindItselfInTheActivityIsRefused() {
    assertThat(new Process("api").main("app_api", "activity=empty").refusal())
        .isEqualTo("the connection role of the main database could not be checked (no SQLSTATE).");
  }

  /** O driver também falha com exceção que não é de SQL, com os mesmos valores na mensagem. */
  @Test
  void failureThatIsNotOfSqlIsRefusedWithoutValues() {
    assertThat(new Process("api").main("app_api", "query=broken").refusal())
        .isEqualTo("the connection role of the main database could not be checked (no SQLSTATE).");

    new Process("api").local().main("app_api", "query=broken").start();
    assertWarning(
        "Local mode: the connection role of the main database could not be checked (no SQLSTATE).");
  }

  @Test
  void databaseThatDoesNotAnswerOnlyWarnsInTheLocalMode() {
    new Process("api").local().main("app_api", "connect=refused").start();

    assertWarning(
        "Local mode: the connection role of the main database could not be checked (SQLSTATE"
            + " 08001).");
  }

  private void assertWarning(String message) {
    assertThat(log.list).hasSize(1);
    ILoggingEvent event = log.list.getFirst();
    assertThat(event.getLevel()).isEqualTo(Level.WARN);
    assertThat(event.getFormattedMessage()).isEqualTo(message).doesNotContain(canary);
    assertThat(event.getThrowableProxy()).isNull();
  }

  // Ponto de importação

  /** A exclusão de configuração automática só alcança o que está no arquivo de importação. */
  @Test
  void bothApplicationsImportTheCheckAndItIsNotAnAutoConfiguration() throws Exception {
    Map<String, Class<?>[]> imports = new LinkedHashMap<>();
    for (String application :
        List.of(OkeiApplication.class.getName(), "io.github.okeimind.ops.cli.OpsToolApplication")) {
      imports.put(application, Class.forName(application).getAnnotation(Import.class).value());
    }

    assertThat(imports.values())
        .allSatisfy(
            imported -> assertThat(imported).contains(DatabaseRoleStartupConfiguration.class));
    assertThat(autoConfigurations())
        .contains("io.github.okeimind.privacy.internal.keys.KeysAutoConfiguration")
        .doesNotContain("DatabaseRole");
  }

  private static String autoConfigurations() throws IOException {
    return new ClassPathResource(
            "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports",
            OkeiApplication.class.getClassLoader())
        .getContentAsString(StandardCharsets.UTF_8);
  }
}
