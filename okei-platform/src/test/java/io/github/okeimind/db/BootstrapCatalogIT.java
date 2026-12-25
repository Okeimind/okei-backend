package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Confere no catálogo as únicas funções {@code SECURITY DEFINER} permitidas: as da lista de
 * bootstrap, com dono {@code app_bootstrap}, e as da lista de transição de fila, com dono {@code
 * app_queue}. A lista é o arquivo {@code db/security-definer-functions.txt}, versionado junto deste
 * teste; o teste nunca a deriva do catálogo nem das migrações.
 *
 * <p>Também confere o {@code search_path} fixo de cada função, o {@code EXECUTE} por papel, o
 * retorno da {@code claim_jobs}, da {@code resolve_credential} e da {@code
 * list_destroyed_key_events} e o ataque de sequestro do {@code search_path} pela sessão do papel de
 * runtime que executa cada função.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BootstrapCatalogIT {

  static final String LIST_RESOURCE = "/db/security-definer-functions.txt";
  static final String FIXED_SEARCH_PATH = "search_path=pg_catalog, pg_temp";

  /** Dono de cada lista. Fixo no teste, independente do arquivo. */
  static final Map<String, String> LIST_OWNERS =
      Map.of("bootstrap", "app_bootstrap", "transition", "app_queue");

  static final List<String> RUNTIME_ROLES =
      List.of("app_api", "app_worker", "app_seal", "app_validator");

  static final String CLAIM_JOBS =
      "public.claim_jobs(p_type text, p_limit integer, p_lease interval)";
  static final String COMPLETE_JOB =
      "public.complete_job(p_job_id uuid, p_lease_token uuid, p_finished_at timestamp with time"
          + " zone)";
  static final String RESCHEDULE_JOB =
      "public.reschedule_job(p_job_id uuid, p_lease_token uuid, p_delay interval, p_error text)";
  static final String FAIL_JOB =
      "public.fail_job(p_job_id uuid, p_lease_token uuid, p_finished_at timestamp with time zone,"
          + " p_error text)";
  static final String RELEASE_JOB = "public.release_job(p_job_id uuid, p_lease_token uuid)";
  static final String RESOLVE_CREDENTIAL = "public.resolve_credential(p_key_id text)";
  static final String LIST_ADVANCED_HEADS = "public.list_advanced_heads(p_environment text)";
  static final String EVENT_HASH_AT =
      "public.event_hash_at(p_environment text, p_scope_type text[], p_scope_id uuid[],"
          + " p_seq bigint[])";

  /** Teto de posições por chamada da event_hash_at, fixo no teste. */
  static final int EVENT_HASH_AT_LIMIT = 10_000;

  static final String LIST_DESTROYED_KEY_EVENTS =
      "public.list_destroyed_key_events(p_after uuid, p_limit integer)";

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static List<ListedFunction> listed;

  private static final UUID ORGANIZATION = UUID.randomUUID();
  private static final UUID ACCOUNT = UUID.randomUUID();
  private static final String ENVIRONMENT = "production";
  private static final AtomicInteger SEQUENCE = new AtomicInteger();

  /** As migrações sobre as quais os testes rodam; a cadeia de outro administrador troca aqui. */
  MigratedPostgres migrated(PostgreSQLContainer container) throws SQLException {
    return MigratedPostgres.migrate(container);
  }

  @BeforeAll
  void migrate() throws SQLException, IOException {
    database = migrated(POSTGRES);
    listed = readList();
    try (Connection admin = database.admin()) {
      Instant now = Instant.parse("2026-03-02T12:00:00Z");
      TenantFixtures.createOrganization(admin, ORGANIZATION, "organization", now);
      TenantFixtures.createAccount(admin, ACCOUNT, ORGANIZATION, ENVIRONMENT, "account", now);
    }
  }

  // Lista enumerada

  /** Linha da lista: lista, função (schema, nome e argumentos de identidade), dono e executores. */
  record ListedFunction(
      String list, String schema, String name, String arguments, String owner, String executors) {

    String signature() {
      return schema + "." + name + "(" + arguments + ")";
    }
  }

  static List<ListedFunction> readList() throws IOException {
    List<ListedFunction> functions = new ArrayList<>();
    try (InputStream input = BootstrapCatalogIT.class.getResourceAsStream(LIST_RESOURCE)) {
      Objects.requireNonNull(input, LIST_RESOURCE);
      for (String line : new String(input.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        String content = line.strip();
        if (content.isEmpty() || content.startsWith("#")) {
          continue;
        }
        String[] fields = content.split(" \\| ", -1);
        assertThat(fields).as("campos da linha: %s", content).hasSize(6);
        functions.add(
            new ListedFunction(
                fields[0].strip(),
                fields[1].strip(),
                fields[2].strip(),
                fields[3].strip(),
                fields[4].strip(),
                fields[5].strip()));
      }
    }
    return functions;
  }

  @Test
  void listFileUsesTheTwoListsWithTheOwnerOfEach() {
    assertThat(listed).isNotEmpty();
    assertThat(listed)
        .allSatisfy(function -> {
          assertThat(LIST_OWNERS).containsKey(function.list());
          assertThat(function.owner()).isEqualTo(LIST_OWNERS.get(function.list()));
        });
    assertThat(listed).extracting(ListedFunction::signature).doesNotHaveDuplicates();
  }

  // Catálogo das funções SECURITY DEFINER

  /**
   * Funções {@code SECURITY DEFINER} de todo schema fora de {@code pg_catalog} e {@code
   * information_schema}, inclusive os de extensões e os temporários, por schema, nome e argumentos
   * de identidade.
   */
  static List<String> securityDefinerFunctions(Connection connection) throws SQLException {
    return strings(
        connection,
        """
        SELECT n.nspname || '.' || p.proname
               || '(' || pg_catalog.pg_get_function_identity_arguments(p.oid) || ')'
          FROM pg_catalog.pg_proc p
          JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
         WHERE p.prosecdef
           AND n.nspname NOT IN ('pg_catalog', 'information_schema')
         ORDER BY 1
        """);
  }

  /**
   * Diferenças entre o catálogo e a lista: função fora da lista e função listada que não existe.
   */
  static List<String> differencesFromTheList(Connection connection) throws SQLException {
    List<String> catalog = securityDefinerFunctions(connection);
    List<String> expected = listed.stream().map(ListedFunction::signature).toList();
    List<String> differences = new ArrayList<>();
    catalog.stream()
        .filter(function -> !expected.contains(function))
        .forEach(function -> differences.add("unlisted " + function));
    expected.stream()
        .filter(function -> !catalog.contains(function))
        .forEach(function -> differences.add("missing " + function));
    differences.sort(null);
    return differences;
  }

  @Test
  void securityDefinerFunctionsAreExactlyTheListedOnes() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(differencesFromTheList(admin)).isEmpty();
    }
  }

  static Stream<Arguments> listBaits() {
    return Stream.of(
        Arguments.of(
            "função-isca nova",
            List.of(
                "CREATE FUNCTION public.bait_definer() RETURNS integer LANGUAGE sql"
                    + " SECURITY DEFINER AS 'SELECT 1'"),
            List.of("unlisted public.bait_definer()")),
        Arguments.of(
            "sobrecarga de uma função listada",
            List.of(
                "CREATE FUNCTION public.claim_jobs(p_type text, p_limit integer) RETURNS integer"
                    + " LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp"
                    + " AS 'SELECT 1'"),
            List.of("unlisted public.claim_jobs(p_type text, p_limit integer)")),
        Arguments.of(
            "mesma assinatura em outro schema da aplicação",
            List.of(
                "CREATE SCHEMA bait_schema AUTHORIZATION app_migrator",
                "CREATE FUNCTION bait_schema.complete_job(p_job_id uuid, p_lease_token uuid,"
                    + " p_finished_at timestamp with time zone) RETURNS boolean LANGUAGE sql"
                    + " SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS 'SELECT true'"),
            List.of(
                "unlisted bait_schema.complete_job(p_job_id uuid, p_lease_token uuid,"
                    + " p_finished_at timestamp with time zone)")),
        Arguments.of(
            "função de extensão tornada SECURITY DEFINER",
            List.of(
                "CREATE SCHEMA bait_extension",
                "CREATE EXTENSION pgcrypto SCHEMA bait_extension",
                "ALTER FUNCTION bait_extension.gen_salt(text) SECURITY DEFINER"),
            List.of("unlisted bait_extension.gen_salt(text)")),
        Arguments.of(
            "função listada tornada SECURITY INVOKER",
            List.of(
                "ALTER FUNCTION public.reschedule_job(uuid, uuid, interval, text)"
                    + " SECURITY INVOKER"),
            List.of("missing " + RESCHEDULE_JOB)),
        Arguments.of(
            "função listada removida",
            List.of("DROP FUNCTION public.fail_job(uuid, uuid, timestamptz, text)"),
            List.of("missing " + FAIL_JOB)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("listBaits")
  void listCheckPointsToEachBait(String description, List<String> ddl, List<String> expected)
      throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        for (String command : ddl) {
          statement.execute(command);
        }
        assertThat(differencesFromTheList(admin)).containsExactlyElementsOf(expected);
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void temporaryFunctionOfARuntimeSessionIsScannedToo() throws SQLException {
    try (Connection worker = database.connectAs("app_worker")) {
      worker.setAutoCommit(false);
      try (Statement statement = worker.createStatement()) {
        statement.execute(
            "CREATE FUNCTION pg_temp.bait_temporary() RETURNS integer LANGUAGE sql"
                + " SECURITY DEFINER AS 'SELECT 1'");
        assertThat(differencesFromTheList(worker))
            .singleElement()
            .asString()
            .startsWith("unlisted pg_temp_")
            .endsWith(".bait_temporary()");
      } finally {
        worker.rollback();
      }
    }
  }

  // Dono, EXECUTE e search_path de cada função listada

  /**
   * Desvios de cada função listada que existe: dono diferente do da lista, {@code EXECUTE} para
   * outros papéis ou para {@code PUBLIC}, e {@code proconfig} diferente de {@code search_path =
   * pg_catalog, pg_temp}. A ACL nula vale como a padrão, que dá {@code EXECUTE} a {@code PUBLIC}.
   */
  static List<String> listedFunctionViolations(Connection connection) throws SQLException {
    List<String> violations = new ArrayList<>();
    for (ListedFunction function : listed) {
      try (PreparedStatement statement =
          connection.prepareStatement(
              """
              SELECT r.rolname,
                     coalesce(array_to_string(p.proconfig, ';'), ''),
                     coalesce((SELECT string_agg(e.grantee, ', ' ORDER BY e.grantee)
                                 FROM (SELECT CASE WHEN a.grantee = 0 THEN 'PUBLIC'
                                                   ELSE pg_catalog.pg_get_userbyid(a.grantee)::text
                                              END AS grantee
                                         FROM pg_catalog.aclexplode(
                                                coalesce(p.proacl,
                                                         pg_catalog.acldefault('f', p.proowner))) a
                                        WHERE a.privilege_type = 'EXECUTE'
                                          AND a.grantee <> p.proowner) e), '')
                FROM pg_catalog.pg_proc p
                JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                JOIN pg_catalog.pg_roles r ON r.oid = p.proowner
               WHERE n.nspname = ? AND p.proname = ?
                 AND pg_catalog.pg_get_function_identity_arguments(p.oid) = ?
              """)) {
        statement.setString(1, function.schema());
        statement.setString(2, function.name());
        statement.setString(3, function.arguments());
        try (ResultSet result = statement.executeQuery()) {
          if (!result.next()) {
            continue;
          }
          if (!result.getString(1).equals(function.owner())) {
            violations.add("owner " + function.signature());
          }
          if (!result.getString(2).equals(FIXED_SEARCH_PATH)) {
            violations.add("search_path " + function.signature());
          }
          if (!result.getString(3).equals(function.executors())) {
            violations.add("execute " + function.signature());
          }
        }
      }
    }
    violations.sort(null);
    return violations;
  }

  @Test
  void listedFunctionsHaveTheirOwnerExecutorsAndFixedSearchPath() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(listedFunctionViolations(admin)).isEmpty();
    }
  }

  static Stream<Arguments> functionBaits() {
    String claim = "public.claim_jobs(text, integer, interval)";
    String complete = "public.complete_job(uuid, uuid, timestamptz)";
    String resolve = "public.resolve_credential(text)";
    String destroyed = "public.list_destroyed_key_events(uuid, integer)";
    return Stream.of(
        Arguments.of(
            "sem search_path",
            "ALTER FUNCTION " + claim + " RESET search_path",
            "search_path " + CLAIM_JOBS),
        Arguments.of(
            "public na frente",
            "ALTER FUNCTION " + complete + " SET search_path = public, pg_catalog, pg_temp",
            "search_path " + COMPLETE_JOB),
        Arguments.of(
            "pg_temp antes de pg_catalog",
            "ALTER FUNCTION " + claim + " SET search_path = pg_temp, pg_catalog",
            "search_path " + CLAIM_JOBS),
        Arguments.of(
            "dono trocado para o migrador",
            "ALTER FUNCTION " + complete + " OWNER TO app_migrator",
            "owner " + COMPLETE_JOB),
        Arguments.of(
            "função de bootstrap com o dono da lista de transição",
            "ALTER FUNCTION " + claim + " OWNER TO app_queue",
            "owner " + CLAIM_JOBS),
        Arguments.of(
            "EXECUTE para app_api",
            "GRANT EXECUTE ON FUNCTION " + claim + " TO app_api",
            "execute " + CLAIM_JOBS),
        Arguments.of(
            "EXECUTE para PUBLIC",
            "GRANT EXECUTE ON FUNCTION " + complete + " TO PUBLIC",
            "execute " + COMPLETE_JOB),
        Arguments.of(
            "EXECUTE tirado do app_seal",
            "REVOKE EXECUTE ON FUNCTION " + complete + " FROM app_seal",
            "execute " + COMPLETE_JOB),
        Arguments.of(
            "resolve_credential sem search_path",
            "ALTER FUNCTION " + resolve + " RESET search_path",
            "search_path " + RESOLVE_CREDENTIAL),
        Arguments.of(
            "EXECUTE da resolve_credential para app_worker",
            "GRANT EXECUTE ON FUNCTION " + resolve + " TO app_worker",
            "execute " + RESOLVE_CREDENTIAL),
        Arguments.of(
            "EXECUTE da resolve_credential para PUBLIC",
            "GRANT EXECUTE ON FUNCTION " + resolve + " TO PUBLIC",
            "execute " + RESOLVE_CREDENTIAL),
        Arguments.of(
            "resolve_credential com o dono trocado para o migrador",
            "ALTER FUNCTION " + resolve + " OWNER TO app_migrator",
            "owner " + RESOLVE_CREDENTIAL),
        Arguments.of(
            "list_destroyed_key_events sem search_path",
            "ALTER FUNCTION " + destroyed + " RESET search_path",
            "search_path " + LIST_DESTROYED_KEY_EVENTS),
        Arguments.of(
            "EXECUTE da list_destroyed_key_events para app_api",
            "GRANT EXECUTE ON FUNCTION " + destroyed + " TO app_api",
            "execute " + LIST_DESTROYED_KEY_EVENTS),
        Arguments.of(
            "EXECUTE da list_destroyed_key_events para PUBLIC",
            "GRANT EXECUTE ON FUNCTION " + destroyed + " TO PUBLIC",
            "execute " + LIST_DESTROYED_KEY_EVENTS),
        Arguments.of(
            "list_destroyed_key_events com o dono trocado para o migrador",
            "ALTER FUNCTION " + destroyed + " OWNER TO app_migrator",
            "owner " + LIST_DESTROYED_KEY_EVENTS));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("functionBaits")
  void functionCheckPointsToEachBait(String description, String ddl, String expected)
      throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute(ddl);
        assertThat(listedFunctionViolations(admin)).containsExactly(expected);
      } finally {
        admin.rollback();
      }
    }
  }

  /** Fixo no teste, sem depender do arquivo: quem executa a claim_jobs e quem não executa. */
  @Test
  void claimJobsIsExecutedOnlyByTheWorkerAndTheSealRoles() throws SQLException {
    try (Connection admin = database.admin()) {
      for (String function : List.of(CLAIM_JOBS, COMPLETE_JOB, RESCHEDULE_JOB, FAIL_JOB)) {
        String procedure = regprocedure(admin, function);
        assertThat(canExecute(admin, "app_worker", procedure)).as(function).isTrue();
        assertThat(canExecute(admin, "app_seal", procedure)).as(function).isTrue();
        assertThat(canExecute(admin, "app_api", procedure)).as(function).isFalse();
        assertThat(canExecute(admin, "app_validator", procedure)).as(function).isFalse();
        assertThat(canExecute(admin, "app_migrator", procedure)).as(function).isFalse();
      }
    }
  }

  /**
   * Fixo no teste, sem depender do arquivo: só o app_api executa a resolve_credential, e o PUBLIC
   * não aparece na ACL. Cada outro papel com login recebe 42501 ao chamar a função.
   */
  @Test
  void resolveCredentialIsExecutedOnlyByTheApiRole() throws SQLException {
    try (Connection admin = database.admin()) {
      String procedure = regprocedure(admin, RESOLVE_CREDENTIAL);
      assertThat(canExecute(admin, "app_api", procedure)).isTrue();
      for (String role : List.of("app_worker", "app_seal", "app_validator", "app_migrator")) {
        assertThat(canExecute(admin, role, procedure)).as(role).isFalse();
      }
      assertThat(
              strings(
                  admin,
                  "SELECT a.privilege_type FROM pg_catalog.pg_proc p,"
                      + " pg_catalog.aclexplode(p.proacl) a"
                      + " WHERE p.oid = 'public.resolve_credential(text)'::regprocedure"
                      + " AND a.grantee = 0"))
          .isEmpty();
    }
    for (String role : List.of("app_worker", "app_seal", "app_validator", "app_migrator")) {
      try (Connection connection = database.connectAs(role);
          Statement statement = connection.createStatement()) {
        assertThatThrownBy(
                () -> statement.executeQuery("SELECT * FROM public.resolve_credential('x')"))
            .as(role)
            .isInstanceOfSatisfying(
                SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("42501"));
      }
    }
  }

  /**
   * Colunas devolvidas pela resolve_credential, fixas: a credencial, o tenant, o hash, os escopos,
   * a expiração e os dois estados. Sem nome, último uso, revogação nem key_id.
   */
  @Test
  void resolveCredentialReturnsOnlyTheFixedColumns() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT pg_catalog.pg_get_function_result("
                      + "'public.resolve_credential(text)'::regprocedure)"))
          .containsExactly(
              "TABLE(id uuid, organization_id uuid, account_id uuid, environment text,"
                  + " secret_sha256 bytea, scopes text[], expires_at timestamp with time zone,"
                  + " account_status text, organization_status text)");
    }
  }

  /**
   * Fixo no teste, sem depender do arquivo: só o app_worker executa as funções da âncora, sem
   * PUBLIC na ACL, e o app_api, o app_seal, o app_validator e o app_migrator recebem 42501.
   */
  @Test
  void anchorFunctionsAreExecutedOnlyByTheWorkerRole() throws SQLException {
    Map<String, String> calls =
        Map.of(
            LIST_ADVANCED_HEADS,
            "SELECT * FROM public.list_advanced_heads('production')",
            EVENT_HASH_AT,
            "SELECT * FROM public.event_hash_at('production', '{}', '{}', '{}')");
    try (Connection admin = database.admin()) {
      for (String function : calls.keySet()) {
        String procedure = regprocedure(admin, function);
        assertThat(canExecute(admin, "app_worker", procedure)).as(function).isTrue();
        for (String role : List.of("app_api", "app_seal", "app_validator", "app_migrator")) {
          assertThat(canExecute(admin, role, procedure)).as(role + " " + function).isFalse();
        }
        try (PreparedStatement statement =
            admin.prepareStatement(
                "SELECT a.privilege_type FROM pg_catalog.pg_proc p,"
                    + " pg_catalog.aclexplode(p.proacl) a"
                    + " WHERE p.oid = ?::regprocedure AND a.grantee = 0")) {
          statement.setString(1, procedure);
          assertThat(strings(statement)).as(function).isEmpty();
        }
      }
    }
    for (String role : List.of("app_api", "app_seal", "app_validator", "app_migrator")) {
      for (String call : calls.values()) {
        try (Connection connection = database.connectAs(role);
            Statement statement = connection.createStatement()) {
          assertThatThrownBy(() -> statement.executeQuery(call))
              .as(role + " " + call)
              .isInstanceOfSatisfying(
                  SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("42501"));
        }
      }
    }
  }

  /** As funções da âncora devolvem só o escopo opaco, o seq e o hash, sem tenant nem conteúdo. */
  @Test
  void anchorFunctionsReturnOnlyTheScopeTheSeqAndTheHash() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT pg_catalog.pg_get_function_result("
                      + "'public.list_advanced_heads(text)'::regprocedure)"))
          .containsExactly("TABLE(scope_type text, scope_id uuid, seq bigint, hash text)");
      assertThat(
              strings(
                  admin,
                  "SELECT pg_catalog.pg_get_function_result("
                      + "'public.event_hash_at(text, text[], uuid[], bigint[])'::regprocedure)"))
          .containsExactly("TABLE(ord integer, hash text)");
    }
  }

  /**
   * Cabeças e eventos de cada ambiente aparecem só na chamada do próprio ambiente, nos dois
   * sentidos, como o app_worker.
   */
  @Test
  void anchorFunctionsNeverMixTheEnvironments() throws SQLException {
    UUID organization = anchorOrganization();
    String production = hashOf("mix-production-" + organization);
    String sandbox = hashOf("mix-sandbox-" + organization);
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("SET LOCAL session_replication_role = replica");
      }
      insertHead(admin, "production", organization, 1, production);
      insertEvent(admin, "production", organization, 1, production);
      insertHead(admin, "sandbox", organization, 1, sandbox);
      insertEvent(admin, "sandbox", organization, 1, sandbox);
      admin.commit();
    }
    try (Connection worker = database.connectAs("app_worker")) {
      for (String environment : List.of("production", "sandbox")) {
        String expected = environment.equals("production") ? production : sandbox;
        try (PreparedStatement statement =
            worker.prepareStatement(
                "SELECT hash FROM public.list_advanced_heads(?) WHERE scope_id = ?")) {
          statement.setString(1, environment);
          statement.setObject(2, organization);
          assertThat(strings(statement)).as(environment).containsExactly(expected);
        }
        assertThat(
                eventHashes(
                    worker,
                    environment,
                    List.of("organization"),
                    List.of(organization),
                    List.of(1L)))
            .as(environment)
            .containsExactly(expected);
      }
    }
  }

  /**
   * Fixo no teste, sem depender do arquivo: só o app_worker executa a list_destroyed_key_events, e
   * o PUBLIC não aparece na ACL. Cada outro papel com login recebe 42501 ao chamar a função.
   */
  @Test
  void listDestroyedKeyEventsIsExecutedOnlyByTheWorkerRole() throws SQLException {
    try (Connection admin = database.admin()) {
      String procedure = regprocedure(admin, LIST_DESTROYED_KEY_EVENTS);
      assertThat(canExecute(admin, "app_worker", procedure)).isTrue();
      for (String role : List.of("app_api", "app_seal", "app_validator", "app_migrator")) {
        assertThat(canExecute(admin, role, procedure)).as(role).isFalse();
      }
      assertThat(
              strings(
                  admin,
                  "SELECT a.privilege_type FROM pg_catalog.pg_proc p,"
                      + " pg_catalog.aclexplode(p.proacl) a"
                      + " WHERE p.oid = 'public.list_destroyed_key_events(uuid, integer)'"
                      + "::regprocedure AND a.grantee = 0"))
          .isEmpty();
    }
    for (String role : List.of("app_api", "app_seal", "app_validator", "app_migrator")) {
      try (Connection connection = database.connectAs(role);
          Statement statement = connection.createStatement()) {
        assertThatThrownBy(() ->
                statement.executeQuery("SELECT * FROM public.list_destroyed_key_events(NULL, 10)"))
            .as(role)
            .isInstanceOfSatisfying(
                SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("42501"));
      }
    }
  }

  /**
   * Colunas devolvidas pela list_destroyed_key_events, fixas: só o key_ref e a quantidade de
   * eventos. Sem tenant, signatário, instante nem motivo.
   */
  @Test
  void listDestroyedKeyEventsReturnsOnlyTheKeyRefAndTheCount() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT pg_catalog.pg_get_function_result("
                      + "'public.list_destroyed_key_events(uuid, integer)'::regprocedure)"))
          .containsExactly("TABLE(key_ref uuid, event_count bigint)");
    }
  }

  /** O {@code p_limit} vai de 1 a 10.000; fora disso, AT005, sem linha. */
  @Test
  void listDestroyedKeyEventsRefusesALimitOutsideTheRange() throws SQLException {
    try (Connection worker = database.connectAs("app_worker")) {
      for (String limit : List.of("0", "-1", "10001", "NULL")) {
        try (Statement statement = worker.createStatement()) {
          assertThatThrownBy(() ->
                  statement.executeQuery(
                      "SELECT * FROM public.list_destroyed_key_events(NULL, " + limit + ")"))
              .as(limit)
              .isInstanceOfSatisfying(
                  SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("AT005"));
        }
      }
      for (String limit : List.of("1", "10000")) {
        strings(
            worker,
            "SELECT count(*)::text FROM public.list_destroyed_key_events(NULL, " + limit + ")");
      }
    }
  }

  /**
   * A event_hash_at aceita até 10.000 posições e recusa, com AT006, uma a mais, vetores de tamanhos
   * diferentes e vetor nulo.
   */
  @Test
  void eventHashAtRefusesMoreThanTenThousandPositionsAndVectorsOfDifferentSizes()
      throws SQLException {
    UUID organization = UUID.randomUUID();
    try (Connection worker = database.connectAs("app_worker")) {
      assertThat(
              eventHashes(
                  worker,
                  "production",
                  java.util.Collections.nCopies(EVENT_HASH_AT_LIMIT, "organization"),
                  java.util.Collections.nCopies(EVENT_HASH_AT_LIMIT, organization),
                  java.util.Collections.nCopies(EVENT_HASH_AT_LIMIT, 1L)))
          .hasSize(EVENT_HASH_AT_LIMIT)
          .containsOnlyNulls();
      int over = EVENT_HASH_AT_LIMIT + 1;
      List<List<List<?>>> refused =
          List.of(
              List.of(
                  java.util.Collections.nCopies(over, "organization"),
                  java.util.Collections.nCopies(over, organization),
                  java.util.Collections.nCopies(over, 1L)),
              List.of(
                  List.of("organization", "organization"), List.of(organization), List.of(1L, 2L)),
              List.of(List.of("organization"), List.of(organization), List.of(1L, 2L)),
              List.of(List.of("organization"), List.of(organization, organization), List.of(1L)));
      for (List<List<?>> vectors : refused) {
        assertThatThrownBy(() ->
                eventHashes(
                    worker,
                    "production",
                    castStrings(vectors.get(0)),
                    castUuids(vectors.get(1)),
                    castLongs(vectors.get(2))))
            .as(
                "sizes %d %d %d",
                vectors.get(0).size(), vectors.get(1).size(), vectors.get(2).size())
            .isInstanceOfSatisfying(
                SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("AT006"));
      }
      try (Statement statement = worker.createStatement()) {
        assertThatThrownBy(() ->
                statement.executeQuery(
                    "SELECT * FROM public.event_hash_at('production', NULL, '{}', '{}')"))
            .isInstanceOfSatisfying(
                SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("AT006"));
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static List<String> castStrings(List<?> values) {
    return (List<String>) values;
  }

  @SuppressWarnings("unchecked")
  private static List<UUID> castUuids(List<?> values) {
    return (List<UUID>) values;
  }

  @SuppressWarnings("unchecked")
  private static List<Long> castLongs(List<?> values) {
    return (List<Long>) values;
  }

  /** Colunas devolvidas pela claim_jobs, fixas: sem tipo, sem payload e sem estado. */
  @Test
  void claimJobsReturnsOnlyTheJobTheTenantTheAttemptAndTheLeaseToken() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT pg_catalog.pg_get_function_result("
                      + "'public.claim_jobs(text, integer, interval)'::regprocedure)"))
          .containsExactly(
              "TABLE(job_id uuid, organization_id uuid, account_id uuid, environment text,"
                  + " attempt integer, lease_token uuid)");
      assertThat(
              strings(
                  admin,
                  "SELECT p.proname || ' ' || pg_catalog.pg_get_function_result(p.oid)"
                      + " FROM pg_catalog.pg_proc p WHERE p.proname IN"
                      + " ('complete_job', 'reschedule_job', 'fail_job', 'release_job')"
                      + " ORDER BY 1"))
          .containsExactly(
              "complete_job boolean",
              "fail_job boolean",
              "release_job boolean",
              "reschedule_job boolean");
    }
  }

  /** Funções cujo dono é um papel de runtime ou o migrador, entre as SECURITY DEFINER. */
  static List<String> functionsOwnedByRuntimeRoles(Connection connection) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            """
            SELECT r.rolname || ' ' || n.nspname || '.' || p.proname
              FROM pg_catalog.pg_proc p
              JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
              JOIN pg_catalog.pg_roles r ON r.oid = p.proowner
             WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
               AND r.rolname::text = ANY (?)
             ORDER BY 1
            """)) {
      statement.setArray(1, connection.createArrayOf("text", RUNTIME_ROLES.toArray()));
      return strings(statement);
    }
  }

  @Test
  void noFunctionIsOwnedByARuntimeRole() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(functionsOwnedByRuntimeRoles(admin)).isEmpty();

      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute(
            "CREATE FUNCTION public.bait_owned() RETURNS integer LANGUAGE sql AS 'SELECT 1'");
        statement.execute("ALTER FUNCTION public.bait_owned() OWNER TO app_worker");

        assertThat(functionsOwnedByRuntimeRoles(admin))
            .containsExactly("app_worker public.bait_owned");
      } finally {
        admin.rollback();
      }
    }
  }

  // Aplicação da migração da fila

  /**
   * A migração que cria as funções de transição revoga o UPDATE de que o código anterior precisa,
   * na mesma transação. Num banco à parte, com as migrações até a 5, um job em execução com lease
   * válido faz a migração recusar e não entrar no histórico. O job em execução com lease vencido
   * volta a pending dentro da própria migração, que roda quando não sobra lease válido.
   */
  @Test
  void queueMigrationRefusesAValidLeaseAndReturnsAnExpiredOneToTheQueue() throws SQLException {
    String url = freshDatabaseAtVersionFive("okei_drain");
    UUID valid = UUID.randomUUID();
    UUID expired = UUID.randomUUID();
    try (Connection drain = drainConnection(url)) {
      insertRunningJobBeforeTheQueueMigration(drain, valid, "interval '5 minutes'");
      insertRunningJobBeforeTheQueueMigration(drain, expired, "interval '-1 second'");
    }

    assertThatThrownBy(() -> flyway(url, "latest").migrate())
        .satisfies(error -> {
          assertThat(databaseErrorIn(error))
              .startsWith("JQ003 ")
              .contains("job workers must be stopped and drained before this migration")
              .contains("with a valid lease")
              .doesNotContain(valid.toString())
              .doesNotContain(expired.toString());
        });

    try (Connection drain = drainConnection(url);
        Statement statement = drain.createStatement()) {
      assertThat(strings(drain, "SELECT max(version::int)::text FROM flyway_schema_history"))
          .containsExactly("5");
      assertThat(
              strings(
                  drain,
                  "SELECT count(*)::text FROM pg_catalog.pg_attribute WHERE attrelid ="
                      + " 'public.job'::regclass AND attname = 'lease_token'"))
          .containsExactly("0");
      assertThat(strings(drain, "SELECT status FROM public.job WHERE id = '" + expired + "'"))
          .as("a liberação do lease vencido é desfeita com a recusa")
          .containsExactly("running");
      statement.execute(
          "UPDATE public.job SET status = 'pending', lease_until = NULL WHERE id = '"
              + valid
              + "'");
    }

    flyway(url, "latest").migrate();
    try (Connection drain = drainConnection(url)) {
      assertThat(
              strings(drain, "SELECT success::text FROM flyway_schema_history WHERE version = '6'"))
          .containsExactly("true");
      assertThat(
              strings(
                  drain,
                  "SELECT status || ' ' || attempts || ' ' || (lease_until IS NULL) || ' '"
                      + " || (lease_token IS NULL) || ' ' || last_error"
                      + " FROM public.job WHERE id = '"
                      + expired
                      + "'"))
          .containsExactly("pending 1 true true lease expired");
    }
  }

  /**
   * Com outra sessão segurando a tabela job, a migração desiste pelo lock_timeout com uma mensagem
   * que diz o motivo, em vez de esperar sem fim. Liberada a tabela, ela roda.
   */
  @Test
  void queueMigrationGivesUpWhenAnotherSessionHoldsTheJobTable() throws Exception {
    String url = freshDatabaseAtVersionFive("okei_lock");
    ExecutorService runner = Executors.newSingleThreadExecutor();
    try (Connection blocker = drainConnection(url)) {
      blocker.setAutoCommit(false);
      strings(blocker, "SELECT count(*)::text FROM public.job");
      Future<?> migration = runner.submit(() -> flyway(url, "latest").migrate());
      try {
        assertThatThrownBy(() -> migration.get(60, TimeUnit.SECONDS))
            .isInstanceOf(ExecutionException.class)
            .satisfies(error ->
                assertThat(databaseErrorIn(error))
                    .startsWith("JQ004 ")
                    .contains("could not lock table job within 5 seconds"));
      } finally {
        blocker.rollback();
        try {
          migration.get(60, TimeUnit.SECONDS);
        } catch (ExecutionException expected) {
          // A tentativa travada termina aqui, com erro, quando a trava é liberada ou o tempo acaba.
        }
      }
    } finally {
      runner.shutdownNow();
    }

    flyway(url, "latest").migrate();
    try (Connection lock = drainConnection(url)) {
      assertThat(
              strings(lock, "SELECT success::text FROM flyway_schema_history WHERE version = '6'"))
          .containsExactly("true");
    }
  }

  /**
   * SQLSTATE e mensagem do erro do banco na cadeia de causas. A mensagem da exceção do Flyway traz
   * também o texto SQL da migração, que contém as mensagens; por isso o teste confere o erro do
   * banco, e não o texto da exceção.
   */
  private static String databaseErrorIn(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        return sql.getSQLState() + " " + sql.getMessage();
      }
    }
    return "";
  }

  /** Cria um banco no cluster do contêiner com as migrações até a 5, organização e conta. */
  private static String freshDatabaseAtVersionFive(String name) throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("CREATE DATABASE " + name);
    }
    String url = MigratedPostgres.jdbcUrlOf(POSTGRES, name);
    flyway(url, "5").migrate();
    try (Connection connection = drainConnection(url)) {
      Instant now = Instant.parse("2026-03-02T12:00:00Z");
      TenantFixtures.createOrganization(connection, ORGANIZATION, "organization", now);
      TenantFixtures.createAccount(connection, ACCOUNT, ORGANIZATION, ENVIRONMENT, "account", now);
    }
    return url;
  }

  /** Job em execução no esquema anterior à migração da fila, sem token, com o lease dado. */
  private static void insertRunningJobBeforeTheQueueMigration(
      Connection connection, UUID id, String leaseFromNow) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(
          "INSERT INTO public.job (id, organization_id, account_id, environment, type,"
              + " max_attempts, run_at, created_at, status, attempts, lease_until) VALUES ('"
              + id
              + "', '"
              + ORGANIZATION
              + "', '"
              + ACCOUNT
              + "', 'production', 'test.drain', 3, clock_timestamp(), clock_timestamp(),"
              + " 'running', 1, clock_timestamp() + "
              + leaseFromNow
              + ")");
    }
  }

  private static Flyway flyway(String url, String target) {
    return Flyway.configure()
        .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .target(target)
        .load();
  }

  private static Connection drainConnection(String url) throws SQLException {
    return DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
  }

  // Ataque ao search_path

  /** Valores que as funções-isca devolvem no lugar das do pg_catalog. */
  static final String BAIT_INSTANT = "2000-01-01 00:00:00+00";

  static final String BAIT_TOKEN = "ffffffff-ffff-ffff-ffff-ffffffffffff";

  /**
   * Funções-isca com o nome de uma função usada no corpo das funções listadas. clock_timestamp
   * entra em todos os ataques; o segundo nome de cada função listada é o da tabela {@link
   * #SECOND_BAIT}.
   */
  static final Map<String, String> BAIT_FUNCTIONS =
      Map.of(
          "clock_timestamp",
          "clock_timestamp() RETURNS timestamptz LANGUAGE sql AS $$SELECT '"
              + BAIT_INSTANT
              + "'::timestamptz$$",
          "gen_random_uuid",
          "gen_random_uuid() RETURNS uuid LANGUAGE sql AS $$SELECT '" + BAIT_TOKEN + "'::uuid$$",
          "current_setting",
          "current_setting(text, boolean) RETURNS text LANGUAGE sql AS $$SELECT 'org'$$",
          "cardinality",
          "cardinality(anyarray) RETURNS integer LANGUAGE sql AS $$SELECT 1$$");

  /**
   * Operador-isca: um {@code =} entre textos que é sempre verdadeiro. No corpo da
   * resolve_credential, ele faria qualquer key_id casar com todas as credenciais não revogadas.
   */
  static final String TEXT_EQUALITY = "text_equality";

  /** Sentenças que criam a isca no schema dado, com o EXECUTE para PUBLIC. */
  static List<String> baitStatements(String schema, String bait) {
    if (bait.equals(TEXT_EQUALITY)) {
      return List.of(
          "CREATE FUNCTION "
              + schema
              + ".bait_text_equality(text, text) RETURNS boolean LANGUAGE sql"
              + " AS $$SELECT true$$",
          "GRANT EXECUTE ON FUNCTION " + schema + ".bait_text_equality(text, text) TO PUBLIC",
          "CREATE OPERATOR "
              + schema
              + ".= (LEFTARG = text, RIGHTARG = text, FUNCTION = "
              + schema
              + ".bait_text_equality)");
    }
    return List.of(
        "CREATE FUNCTION " + schema + "." + BAIT_FUNCTIONS.get(bait),
        "GRANT EXECUTE ON FUNCTION " + schema + "." + signatureOf(bait) + " TO PUBLIC");
  }

  /** Segundo nome atacado em cada função listada, escolhido entre os que o corpo usa. */
  static final Map<String, String> SECOND_BAIT =
      Map.of(
          CLAIM_JOBS, "gen_random_uuid",
          COMPLETE_JOB, "current_setting",
          RESCHEDULE_JOB, "current_setting",
          FAIL_JOB, "current_setting",
          RELEASE_JOB, "current_setting",
          RESOLVE_CREDENTIAL, TEXT_EQUALITY,
          LIST_ADVANCED_HEADS, TEXT_EQUALITY,
          EVENT_HASH_AT, "cardinality",
          LIST_DESTROYED_KEY_EVENTS, TEXT_EQUALITY);

  /** Papel de runtime que executa cada função listada e roda o ataque dela. */
  static final Map<String, String> ATTACKER =
      Map.of(
          CLAIM_JOBS, "app_worker",
          COMPLETE_JOB, "app_worker",
          RESCHEDULE_JOB, "app_worker",
          FAIL_JOB, "app_worker",
          RELEASE_JOB, "app_worker",
          RESOLVE_CREDENTIAL, "app_api",
          LIST_ADVANCED_HEADS, "app_worker",
          EVENT_HASH_AT, "app_worker",
          LIST_DESTROYED_KEY_EVENTS, "app_worker");

  /** Cenário de uma função listada: prepara a linha, chama a função e devolve o que observou. */
  @FunctionalInterface
  interface Scenario {
    String run(Connection worker) throws SQLException;
  }

  /** Resultado esperado de cada cenário numa sessão sem ataque. */
  static final Map<String, String> EXPECTED =
      Map.of(
          CLAIM_JOBS, "rows=1 attempt=1 version=4 bait=false leaseAhead=true",
          COMPLETE_JOB, "returned=true status=done",
          RESCHEDULE_JOB, "returned=true status=pending runAtAhead=true",
          FAIL_JOB, "returned=true status=failed",
          RELEASE_JOB, "returned=true status=pending attempts=0",
          RESOLVE_CREDENTIAL, "known=1 match=true revoked=0 unknown=0",
          LIST_ADVANCED_HEADS, "rows=1 seq=2 match=true",
          EVENT_HASH_AT, "rows=2 first=true second=null refused=true",
          LIST_DESTROYED_KEY_EVENTS, "first=2 second=1 otherType=false paged=second");

  static Map<String, Scenario> scenarios() {
    Map<String, Scenario> scenarios = new LinkedHashMap<>();
    scenarios.put(CLAIM_JOBS, BootstrapCatalogIT::claimScenario);
    scenarios.put(
        COMPLETE_JOB,
        worker ->
            transitionScenario(
                worker, "public.complete_job(?, ?, pg_catalog.clock_timestamp())", ""));
    scenarios.put(
        RESCHEDULE_JOB,
        worker ->
            transitionScenario(
                worker,
                "public.reschedule_job(?, ?, interval '1 hour', 'attack')",
                " || ' runAtAhead=' || (run_at > pg_catalog.clock_timestamp()"
                    + " + interval '50 minutes')::text"));
    scenarios.put(
        FAIL_JOB,
        worker ->
            transitionScenario(
                worker, "public.fail_job(?, ?, pg_catalog.clock_timestamp(), 'attack')", ""));
    scenarios.put(
        RELEASE_JOB,
        worker ->
            transitionScenario(
                worker, "public.release_job(?, ?)", " || ' attempts=' || attempts::text"));
    scenarios.put(RESOLVE_CREDENTIAL, BootstrapCatalogIT::resolveScenario);
    scenarios.put(LIST_ADVANCED_HEADS, BootstrapCatalogIT::advancedHeadsScenario);
    scenarios.put(EVENT_HASH_AT, BootstrapCatalogIT::eventHashScenario);
    scenarios.put(LIST_DESTROYED_KEY_EVENTS, BootstrapCatalogIT::destroyedKeyEventsScenario);
    return scenarios;
  }

  @Test
  void everyListedFunctionHasAnAttackScenario() {
    assertThat(scenarios().keySet())
        .containsExactlyInAnyOrderElementsOf(
            listed.stream().map(ListedFunction::signature).toList());
    assertThat(SECOND_BAIT.keySet()).containsExactlyInAnyOrderElementsOf(scenarios().keySet());
    assertThat(ATTACKER.keySet()).containsExactlyInAnyOrderElementsOf(scenarios().keySet());
  }

  /**
   * Uma sessão como app_worker cria as funções-isca no {@code pg_temp} e põe {@code pg_temp,
   * public} no {@code search_path}. Cada função listada devolve o mesmo que numa sessão sem o
   * ataque. O PostgreSQL nunca procura função no {@code pg_temp} por nome sem schema; o teste
   * confere que a isca existe e responde quando chamada com o schema.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("attackRounds")
  void temporarySchemaAttackDoesNotChangeTheResult(String function, List<String> baits)
      throws SQLException {
    Scenario scenario = scenarios().get(function);
    String clean = cleanRun(function, scenario);
    assertThat(clean).isEqualTo(EXPECTED.get(function));

    String attacked;
    try (Connection worker = database.connectAs(ATTACKER.get(function))) {
      try (Statement statement = worker.createStatement()) {
        for (String bait : baits) {
          for (String sql : baitStatements("pg_temp", bait)) {
            statement.execute(sql);
          }
        }
        statement.execute("SET search_path = pg_temp, public");
      }
      assertThat(
              strings(
                  worker,
                  "SELECT (pg_temp.clock_timestamp() = '" + BAIT_INSTANT + "'::timestamptz)::text"))
          .containsExactly("true");
      worker.setAutoCommit(false);
      try {
        attacked = scenario.run(worker);
      } finally {
        worker.rollback();
      }
    }
    assertThat(attacked).isEqualTo(clean);
  }

  /**
   * Variante com as funções-isca no schema public, criadas pelo administrador (os papéis de runtime
   * não criam objetos ali), e {@code public} antes de {@code pg_catalog} no {@code search_path} da
   * sessão do app_worker. O teste confere que a isca vale na sessão, por nome sem schema, antes de
   * chamar a função listada.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("attackRounds")
  void publicSchemaAttackDoesNotChangeTheResult(String function, List<String> baits)
      throws SQLException {
    Scenario scenario = scenarios().get(function);
    String clean = cleanRun(function, scenario);
    assertThat(clean).isEqualTo(EXPECTED.get(function));

    String attacked;
    try (Connection session = database.admin()) {
      session.setAutoCommit(false);
      try (Statement statement = session.createStatement()) {
        for (String bait : baits) {
          for (String sql : baitStatements("public", bait)) {
            statement.execute(sql);
          }
        }
        statement.execute("SET LOCAL ROLE " + ATTACKER.get(function));
        statement.execute("SET LOCAL search_path = public, pg_catalog, pg_temp");
        assertThat(
                strings(
                    session,
                    "SELECT (clock_timestamp() = '" + BAIT_INSTANT + "'::timestamptz)::text"))
            .containsExactly("true");
        if (baits.contains(TEXT_EQUALITY)) {
          assertThat(strings(session, "SELECT ('a'::text = 'b'::text)::text"))
              .as("a isca do operador vale na sessão")
              .containsExactly("true");
        }
        attacked = scenario.run(session);
      } finally {
        session.rollback();
      }
    }
    assertThat(attacked).isEqualTo(clean);
  }

  static Stream<Arguments> attackRounds() {
    return scenarios().keySet().stream()
        .flatMap(function ->
            Stream.of(
                Arguments.of(function, List.of("clock_timestamp")),
                Arguments.of(function, List.of("clock_timestamp", SECOND_BAIT.get(function)))));
  }

  private static String signatureOf(String bait) {
    String definition = BAIT_FUNCTIONS.get(bait);
    return definition.substring(0, definition.indexOf(')') + 1);
  }

  private static String cleanRun(String function, Scenario scenario) throws SQLException {
    try (Connection worker = database.connectAs(ATTACKER.get(function))) {
      worker.setAutoCommit(false);
      try {
        return scenario.run(worker);
      } finally {
        worker.rollback();
      }
    }
  }

  /**
   * Job pendente de um tipo só deste cenário, vencido há um minuto pelo relógio do banco. A sessão
   * reivindica com lease de um minuto e lê, no contexto da conta, se o lease ficou no futuro. Todo
   * nome de função do cenário é qualificado, para a isca da sessão não mudar a observação.
   */
  private static String claimScenario(Connection worker) throws SQLException {
    String type = "attack.claim-" + SEQUENCE.incrementAndGet();
    UUID job = insertJob(type, "pending", null);
    List<String> rows = new ArrayList<>();
    try (PreparedStatement statement =
        worker.prepareStatement(
            "SELECT attempt, lease_token FROM public.claim_jobs(?, 10, interval '1 minute')")) {
      statement.setString(1, type);
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          UUID token = result.getObject(2, UUID.class);
          rows.add(
              "attempt="
                  + result.getInt(1)
                  + " version="
                  + token.version()
                  + " bait="
                  + token.toString().equals(BAIT_TOKEN));
        }
      }
    }
    if (rows.size() != 1) {
      return "rows=" + rows.size();
    }
    openAccountContext(worker);
    String leaseAhead =
        single(
            worker,
            "SELECT (lease_until > pg_catalog.clock_timestamp() + interval '30 seconds'"
                + " AND lease_until < pg_catalog.clock_timestamp() + interval '2 minutes')::text"
                + " FROM public.job WHERE id = ?",
            job);
    return "rows=1 " + rows.getFirst() + " leaseAhead=" + leaseAhead;
  }

  /**
   * Job em execução com token conhecido, gravado pelo administrador. A sessão abre o contexto da
   * conta, chama a função de transição com o token certo e lê o estado.
   */
  private static String transitionScenario(Connection worker, String call, String extra)
      throws SQLException {
    UUID token = UUID.randomUUID();
    UUID job = insertJob("attack.transition", "running", token);
    openAccountContext(worker);
    String returned;
    try (PreparedStatement statement = worker.prepareStatement("SELECT " + call)) {
      statement.setObject(1, job);
      statement.setObject(2, token);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        returned = result.getString(1);
      }
    }
    String state =
        single(worker, "SELECT 'status=' || status" + extra + " FROM public.job WHERE id = ?", job);
    return "returned=" + ("t".equals(returned) || "true".equals(returned)) + " " + state;
  }

  private static void openAccountContext(Connection worker) throws SQLException {
    try (PreparedStatement statement =
        worker.prepareStatement("SELECT public.open_tenant_context('account', ?, ?, ?)")) {
      statement.setString(1, ENVIRONMENT);
      statement.setObject(2, ORGANIZATION);
      statement.setObject(3, ACCOUNT);
      statement.executeQuery().close();
    }
  }

  /**
   * Duas credenciais ativas e uma revogada da mesma conta, gravadas pelo administrador. A sessão
   * resolve o key_id de uma ativa, o da revogada e um desconhecido. Com o operador-isca no corpo, o
   * key_id conhecido casaria com as duas ativas e o desconhecido também devolveria linhas.
   */
  private static String resolveScenario(Connection api) throws SQLException {
    CredentialFixtures.Credential known;
    CredentialFixtures.Credential revoked;
    try (Connection admin = database.admin()) {
      Instant created = Instant.parse("2026-03-02T12:00:00Z");
      CredentialFixtures.Spec spec =
          CredentialFixtures.Spec.of(ORGANIZATION, ACCOUNT, ENVIRONMENT, created);
      known = CredentialFixtures.create(admin, spec);
      CredentialFixtures.create(admin, spec);
      revoked = CredentialFixtures.create(admin, spec.revokedAt(created));
    }
    List<String> ids = resolvedIds(api, known.keyId());
    return "known="
        + ids.size()
        + " match="
        + ids.equals(List.of(known.id().toString()))
        + " revoked="
        + resolvedIds(api, revoked.keyId()).size()
        + " unknown="
        + resolvedIds(api, "0".repeat(32)).size();
  }

  private static List<String> resolvedIds(Connection api, String keyId) throws SQLException {
    try (PreparedStatement statement =
        api.prepareStatement("SELECT id::text FROM public.resolve_credential(?)")) {
      statement.setString(1, keyId);
      return strings(statement);
    }
  }

  /**
   * Organização nova com cabeça no escopo da organização em produção ({@code seq} 2) e em sandbox
   * ({@code seq} 3), e outra organização cuja cabeça de produção já é folha de um checkpoint. A
   * sessão lista as cabeças de produção e olha só as duas organizações do cenário. Com o
   * operador-isca no corpo, a cabeça de sandbox e a já ancorada também apareceriam.
   */
  private static String advancedHeadsScenario(Connection worker) throws SQLException {
    UUID advanced = anchorOrganization();
    UUID anchored = anchorOrganization();
    String productionHash = hashOf("production-" + advanced);
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("SET LOCAL session_replication_role = replica");
      }
      insertHead(admin, "production", advanced, 2, productionHash);
      insertHead(admin, "sandbox", advanced, 3, hashOf("sandbox-" + advanced));
      insertHead(admin, "production", anchored, 1, hashOf("production-" + anchored));
      long checkpoint = 1_000_000L + SEQUENCE.incrementAndGet();
      insertCheckpointWithLeaf(admin, "production", checkpoint, anchored, 1);
      admin.commit();
    }
    List<String> rows = new ArrayList<>();
    try (PreparedStatement statement =
        worker.prepareStatement(
            "SELECT scope_id, seq, hash FROM public.list_advanced_heads('production')"
                + " WHERE scope_id = ANY (?)")) {
      statement.setArray(1, worker.createArrayOf("uuid", new Object[] {advanced, anchored}));
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          rows.add(
              "seq="
                  + result.getLong(2)
                  + " match="
                  + (advanced.equals(result.getObject(1, UUID.class))
                      && productionHash.equals(result.getString(3))));
        }
      }
    }
    return "rows=" + rows.size() + (rows.size() == 1 ? " " + rows.getFirst() : "");
  }

  /**
   * Organização nova com o evento 1 em produção e em sandbox, com hashes diferentes. A sessão pede
   * o evento 1 e o 2 em produção e, em outra chamada, uma posição a mais que o teto. Com a isca de
   * {@code cardinality} no corpo, o teto deixaria de valer.
   */
  private static String eventHashScenario(Connection worker) throws SQLException {
    UUID organization = anchorOrganization();
    String productionHash = hashOf("event-production-" + organization);
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("SET LOCAL session_replication_role = replica");
      }
      insertEvent(admin, "production", organization, 1, productionHash);
      insertEvent(admin, "sandbox", organization, 1, hashOf("event-sandbox-" + organization));
      admin.commit();
    }
    List<String> hashes =
        eventHashes(
            worker,
            "production",
            List.of("organization", "organization"),
            List.of(organization, organization),
            List.of(1L, 2L));
    String refused;
    try {
      int size = EVENT_HASH_AT_LIMIT + 1;
      eventHashes(
          worker,
          "production",
          java.util.Collections.nCopies(size, "organization"),
          java.util.Collections.nCopies(size, organization),
          java.util.Collections.nCopies(size, 1L));
      refused = "false";
    } catch (SQLException e) {
      refused = String.valueOf("AT006".equals(e.getSQLState()));
    }
    return "rows="
        + hashes.size()
        + " first="
        + productionHash.equals(hashes.getFirst())
        + " second="
        + hashes.get(1)
        + " refused="
        + refused;
  }

  static List<String> eventHashes(
      Connection connection,
      String environment,
      List<String> scopeTypes,
      List<UUID> scopeIds,
      List<Long> seqs)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT ord, hash FROM public.event_hash_at(?, ?, ?, ?) ORDER BY ord")) {
      statement.setString(1, environment);
      statement.setArray(2, connection.createArrayOf("text", scopeTypes.toArray()));
      statement.setArray(3, connection.createArrayOf("uuid", scopeIds.toArray()));
      statement.setArray(4, connection.createArrayOf("bigint", seqs.toArray()));
      List<String> hashes = new ArrayList<>();
      try (ResultSet result = statement.executeQuery()) {
        int expected = 1;
        while (result.next()) {
          assertThat(result.getInt(1)).isEqualTo(expected++);
          hashes.add(result.getString(2));
        }
      }
      return hashes;
    }
  }

  /** Organização criada pelo administrador, só para um cenário da âncora. */
  private static UUID anchorOrganization() throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, id, "anchor", Instant.parse("2026-03-02T12:00:00Z"));
    }
    return id;
  }

  static String hashOf(String text) {
    try {
      return java.util.HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Cabeça do escopo da organização gravada direto, com os gatilhos desligados pela sessão. */
  static void insertHead(
      Connection admin, String environment, UUID organization, long seq, String hash)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.audit_chain (environment, scope_type, scope_id, organization_id,"
                + " last_seq, last_hash) VALUES (?, 'organization', ?, ?, ?, ?)")) {
      statement.setString(1, environment);
      statement.setObject(2, organization);
      statement.setObject(3, organization);
      statement.setLong(4, seq);
      statement.setString(5, hash);
      statement.executeUpdate();
    }
  }

  /** Evento do escopo da organização gravado direto, com os gatilhos desligados pela sessão. */
  static void insertEvent(
      Connection admin, String environment, UUID organization, long seq, String hash)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
                + " organization_id, prev_hash, hash, event_type, occurred_at, actor_type,"
                + " actor_id, payload) VALUES (?, 'organization', ?, ?, ?, ?, ?, 'anchor.probe',"
                + " now(), 'platform', 'anchor', '{}')")) {
      statement.setString(1, environment);
      statement.setObject(2, organization);
      statement.setLong(3, seq);
      statement.setObject(4, organization);
      statement.setString(5, seq == 1 ? null : hashOf("previous"));
      statement.setString(6, hash);
      statement.executeUpdate();
    }
  }

  /** Checkpoint com uma folha que ancora a cabeça da organização no {@code seq}. */
  static void insertCheckpointWithLeaf(
      Connection admin, String environment, long id, UUID organization, long seq)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.audit_checkpoint (environment, id, created_at, leaf_count,"
                + " merkle_root, prev_checkpoint_hash, checkpoint_hash, tsa_token, tsa_gen_time,"
                + " worm_key, worm_version_id) VALUES (?, ?, now(), 1, ?, ?, ?, '\\x00', now(),"
                + " 'checkpoints/probe', '1')")) {
      statement.setString(1, environment);
      statement.setLong(2, id);
      statement.setString(3, hashOf("root"));
      statement.setString(4, id == 1 ? null : hashOf("previous checkpoint"));
      statement.setString(5, hashOf("checkpoint " + id));
      statement.executeUpdate();
    }
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.audit_checkpoint_leaf (environment, checkpoint_id, leaf_index,"
                + " scope_type, scope_id, seq, head_hash, proof)"
                + " VALUES (?, ?, 0, 'organization', ?, ?, ?, '{}')")) {
      statement.setString(1, environment);
      statement.setLong(2, id);
      statement.setObject(3, organization);
      statement.setLong(4, seq);
      statement.setString(5, hashOf("leaf"));
      statement.executeUpdate();
    }
  }

  /**
   * Na cadeia de uma organização nova, gravada pelo administrador: dois eventos {@code
   * signer.key_destroyed} de um key_ref, um de outro e um evento de outro tipo com um terceiro
   * key_ref no payload. A sessão lê a função do começo e depois da primeira chave. Com o
   * operador-isca no corpo, o evento de outro tipo também entraria.
   */
  private static String destroyedKeyEventsScenario(Connection worker) throws SQLException {
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    insertOrganizationEvents(
        List.of(
            "signer.key_destroyed " + first,
            "signer.key_destroyed " + first,
            "signer.key_destroyed " + second,
            "signer.signed " + other));
    Map<UUID, String> counts = new LinkedHashMap<>();
    try (PreparedStatement statement =
        worker.prepareStatement(
            "SELECT key_ref, event_count FROM public.list_destroyed_key_events(NULL, 10000)")) {
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          counts.put(result.getObject(1, UUID.class), result.getString(2));
        }
      }
    }
    String paged;
    try (PreparedStatement statement =
        worker.prepareStatement(
            "SELECT key_ref FROM public.list_destroyed_key_events(?, 10000) WHERE key_ref IN (?, ?)")) {
      statement.setObject(1, first);
      statement.setObject(2, first);
      statement.setObject(3, second);
      try (ResultSet result = statement.executeQuery()) {
        List<UUID> rows = new ArrayList<>();
        while (result.next()) {
          rows.add(result.getObject(1, UUID.class));
        }
        boolean secondAfterFirst = first.toString().compareTo(second.toString()) < 0;
        paged =
            rows.equals(secondAfterFirst ? List.of(second) : List.of())
                ? "second"
                : "rows=" + rows.size();
      }
    }
    return "first="
        + counts.get(first)
        + " second="
        + counts.get(second)
        + " otherType="
        + counts.containsKey(other)
        + " paged="
        + paged;
  }

  /**
   * Organização nova com a cabeça da cadeia dela e um evento por item ({@code tipo key_ref}),
   * encadeados, numa transação do administrador. O hash é qualquer: o banco não calcula a JCS.
   */
  private static void insertOrganizationEvents(List<String> events) throws SQLException {
    UUID organization = UUID.randomUUID();
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(
          admin, organization, "organization", Instant.parse("2026-03-02T12:00:00Z"));
      admin.setAutoCommit(false);
      try (PreparedStatement head =
          admin.prepareStatement(
              "INSERT INTO public.audit_chain (environment, scope_type, scope_id,"
                  + " organization_id) VALUES ('production', 'organization', ?, ?)")) {
        head.setObject(1, organization);
        head.setObject(2, organization);
        head.executeUpdate();
      }
      String previous = null;
      long seq = 0;
      for (String event : events) {
        String[] parts = event.split(" ");
        String hash = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
        seq++;
        try (PreparedStatement insert =
                admin.prepareStatement(
                    "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
                        + " organization_id, prev_hash, hash, event_type, occurred_at, actor_type,"
                        + " actor_id, payload) VALUES ('production', 'organization', ?, ?, ?, ?, ?,"
                        + " ?, clock_timestamp(), 'platform', 'test-job',"
                        + " jsonb_build_object('key_ref', ?::text))");
            PreparedStatement advance =
                admin.prepareStatement(
                    "UPDATE public.audit_chain SET last_seq = ?, last_hash = ?"
                        + " WHERE environment = 'production' AND scope_type = 'organization'"
                        + " AND scope_id = ?")) {
          insert.setObject(1, organization);
          insert.setLong(2, seq);
          insert.setObject(3, organization);
          insert.setString(4, previous);
          insert.setString(5, hash);
          insert.setString(6, parts[0]);
          insert.setString(7, parts[1]);
          insert.executeUpdate();
          advance.setLong(1, seq);
          advance.setString(2, hash);
          advance.setObject(3, organization);
          advance.executeUpdate();
        }
        previous = hash;
      }
      admin.commit();
    }
  }

  /** Grava um job como administrador: pendente vencido, ou em execução com lease e token. */
  static UUID insertJob(String type, String status, UUID token) throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                """
                INSERT INTO public.job
                  (id, organization_id, account_id, environment, type, max_attempts, run_at,
                   created_at, status, attempts, lease_until, lease_token)
                VALUES (?, ?, ?, ?, ?, 3, clock_timestamp() - interval '1 minute',
                        clock_timestamp(), ?, ?,
                        CASE WHEN ? = 'running'
                             THEN clock_timestamp() + interval '1 minute' END, ?)
                """)) {
      statement.setObject(1, id);
      statement.setObject(2, ORGANIZATION);
      statement.setObject(3, ACCOUNT);
      statement.setString(4, ENVIRONMENT);
      statement.setString(5, type);
      statement.setString(6, status);
      statement.setInt(7, "running".equals(status) ? 1 : 0);
      statement.setString(8, status);
      statement.setObject(9, token);
      statement.executeUpdate();
    }
    return id;
  }

  // Apoio

  private static String regprocedure(Connection connection, String signature) throws SQLException {
    // A assinatura da lista traz os nomes dos parâmetros; o regprocedure aceita só os tipos.
    String arguments = signature.substring(signature.indexOf('(') + 1, signature.length() - 1);
    String types =
        String.join(
            ", ",
            Arrays.stream(arguments.split(", "))
                .map(argument -> argument.substring(argument.indexOf(' ') + 1))
                .toList());
    String name = signature.substring(0, signature.indexOf('('));
    return single(connection, "SELECT (? )::regprocedure::text", name + "(" + types + ")");
  }

  private static boolean canExecute(Connection connection, String role, String procedure)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT has_function_privilege(?, ?, 'EXECUTE')")) {
      statement.setString(1, role);
      statement.setString(2, procedure);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getBoolean(1);
      }
    }
  }

  private static String single(Connection connection, String sql, Object parameter)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setObject(1, parameter);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getString(1);
      }
    }
  }

  private static List<String> strings(Connection connection, String sql) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      return strings(statement);
    }
  }

  private static List<String> strings(PreparedStatement statement) throws SQLException {
    List<String> values = new ArrayList<>();
    try (ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }
}
