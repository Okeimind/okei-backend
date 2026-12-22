package io.github.okeimind.audit;

import static io.github.okeimind.audit.AuditFixtures.PRODUCTION;
import static io.github.okeimind.audit.AuditFixtures.exec;
import static io.github.okeimind.audit.AuditFixtures.failureOf;
import static io.github.okeimind.audit.AuditFixtures.insertEvent;
import static io.github.okeimind.audit.AuditFixtures.someHash;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditFixtures.StoredEvent;
import io.github.okeimind.audit.AuditFixtures.Tenant;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.logging.LogTestData;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Cabeça da cadeia protegida por gatilho, sem função {@code SECURITY DEFINER}: cada ataque roda com
 * SQL direto pelo papel de runtime real, no contexto da conta, e o do dono e do administrador pela
 * conexão deles. O append normal é o controle, e o append seguinte aos ataques não deixa lacuna.
 *
 * <p>Limite declarado: com SQL direto, o papel de runtime grava um evento bem encadeado com o hash
 * errado, porque o banco não calcula a JCS. Quem reprova esse evento é o verificador.
 */
@Testcontainers
class AuditChainHeadIT {

  private static final List<String> APPEND_ROLES = List.of("app_api", "app_worker", "app_seal");
  private static final String NOT_CHAINED = "AT003";
  private static final String HEAD_REFUSED = "AT002";
  private static final String NOT_COVERED = "AT004";
  private static final String INSUFFICIENT_PRIVILEGE = "42501";
  private static final String FOREIGN_KEY = "23503";

  /** Privilégios esperados dos papéis de runtime em audit_chain. Lista fixa. */
  private static final List<String> HEAD_GRANTS =
      List.of(
          "app_api column UPDATE last_hash",
          "app_api column UPDATE last_seq",
          "app_api table INSERT",
          "app_api table SELECT",
          "app_seal column UPDATE last_hash",
          "app_seal column UPDATE last_seq",
          "app_seal table INSERT",
          "app_seal table SELECT",
          "app_worker column UPDATE last_hash",
          "app_worker column UPDATE last_seq",
          "app_worker table INSERT",
          "app_worker table SELECT");

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static Tenant tenant;
  private static Tenant sibling;
  private static AuditActor actor;
  private static AuditApp app;

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    UUID organization = AuditFixtures.organization(database);
    tenant = AuditFixtures.account(database, organization, PRODUCTION);
    sibling = AuditFixtures.account(database, organization, PRODUCTION);
    actor = AuditActor.credential(UUID.randomUUID(), tenant.accountId());
    app = AuditApp.start(POSTGRES, database, "app_api", 2, AuditApp.FreePayloadApplication.class);
  }

  @AfterAll
  static void stop() {
    if (app != null) {
      app.close();
    }
  }

  /** Escopo novo com dois eventos gravados pelo append. */
  private static AuditScope newEnvelope() {
    try {
      return AuditScope.envelope(AuditFixtures.envelope(database, tenant));
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static AuditScope chainWithTwoEvents() {
    AuditScope scope = newEnvelope();
    app.startChain(tenant.account(), scope);
    app.append(tenant.account(), actor, scope, "envelope.created", Map.of());
    app.append(tenant.account(), actor, scope, "envelope.sent", Map.of());
    return scope;
  }

  private static List<StoredEvent> events(AuditScope scope) throws SQLException {
    try (Connection admin = database.admin()) {
      return AuditFixtures.events(admin, PRODUCTION, scope);
    }
  }

  private static String headUpdate(String assignments) {
    return "UPDATE public.audit_chain SET "
        + assignments
        + " WHERE environment = 'production' AND scope_type = ? AND scope_id = ?";
  }

  private static String asRuntime(AuditScope scope, String sql, Object... parameters)
      throws SQLException {
    Object[] all = new Object[parameters.length + 2];
    System.arraycopy(parameters, 0, all, 0, parameters.length);
    all[parameters.length] = scope.type().value();
    all[parameters.length + 1] = scope.id();
    return failureOf(database, "app_api", tenant.account(), false, c -> exec(c, sql, all));
  }

  @Test
  void headStartsEmptyAndTheAppendIsTheControl() throws SQLException {
    AuditScope scope = newEnvelope();
    app.startChain(tenant.account(), scope);
    try (Connection admin = database.admin()) {
      assertThat(AuditFixtures.head(admin, PRODUCTION, scope)).containsExactly("0", "");
    }

    AuditScope chained = chainWithTwoEvents();
    AuditAppendConcurrencyIT.assertChain(events(chained), 2);
  }

  @Test
  void runtimeRolesUpdateOnlyTheTwoHeadColumns() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(headGrants(admin)).containsExactlyElementsOf(HEAD_GRANTS);
    }
  }

  /** Isca: o UPDATE de tabela no lugar do de coluna aparece na matriz. */
  @Test
  void headGrantCheckPointsToATableUpdateGrant() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("GRANT UPDATE ON public.audit_chain TO app_worker");
        assertThat(headGrants(admin)).contains("app_worker table UPDATE");
        assertThat(headGrants(admin)).isNotEqualTo(HEAD_GRANTS);
      } finally {
        admin.rollback();
      }
    }
  }

  @Test
  void advancingTheHeadWithoutAnEventIsRefused() throws SQLException {
    AuditScope scope = chainWithTwoEvents();
    String last = events(scope).getLast().hash();

    assertThat(asRuntime(scope, headUpdate("last_seq = 3, last_hash = ?"), someHash()))
        .isEqualTo(HEAD_REFUSED);
    assertThat(asRuntime(scope, headUpdate("last_seq = 3, last_hash = ?"), last))
        .isEqualTo(HEAD_REFUSED);
    assertThat(asRuntime(scope, headUpdate("last_seq = 7, last_hash = ?"), someHash()))
        .isEqualTo(HEAD_REFUSED);
    assertNextAppendLeavesNoGap(scope);
  }

  @Test
  void advancingMoreThanOneRetreatingOrSwappingTheHashIsRefused() throws SQLException {
    AuditScope scope = chainWithTwoEvents();
    List<StoredEvent> events = events(scope);
    String third = someHash();

    String skipped =
        failureOf(
            database,
            "app_api",
            tenant.account(),
            false,
            c -> {
              insertEvent(
                  c,
                  PRODUCTION,
                  scope,
                  3,
                  tenant.organizationId(),
                  tenant.accountId(),
                  events.getLast().hash(),
                  third);
              exec(
                  c,
                  headUpdate("last_seq = 4, last_hash = ?"),
                  third,
                  scope.type().value(),
                  scope.id());
            });
    assertThat(skipped).isEqualTo(HEAD_REFUSED);
    assertThat(
            asRuntime(scope, headUpdate("last_seq = 1, last_hash = ?"), events.getFirst().hash()))
        .isEqualTo(HEAD_REFUSED);
    assertThat(asRuntime(scope, headUpdate("last_hash = ?"), someHash())).isEqualTo(HEAD_REFUSED);
    assertNextAppendLeavesNoGap(scope);
  }

  @Test
  void changingAnotherHeadColumnIsRefused() throws SQLException {
    AuditScope scope = chainWithTwoEvents();

    // Sem privilégio na coluna, o papel de runtime recebe 42501.
    assertThat(asRuntime(scope, headUpdate("scope_id = ?"), UUID.randomUUID()))
        .isEqualTo(INSUFFICIENT_PRIVILEGE);
    // Com o privilégio concedido numa transação desfeita, o gatilho recusa.
    String withGrant =
        failureOf(
            database,
            "admin",
            null,
            false,
            c -> {
              exec(c, "GRANT UPDATE (scope_id, account_id) ON public.audit_chain TO app_api");
              exec(c, "SET LOCAL ROLE app_api");
              AuditFixtures.openContext(c, tenant.account());
              exec(
                  c,
                  headUpdate("scope_id = ?"),
                  UUID.randomUUID(),
                  scope.type().value(),
                  scope.id());
            });
    assertThat(withGrant).isEqualTo(HEAD_REFUSED);
    assertNextAppendLeavesNoGap(scope);
  }

  @Test
  void deletingOrTruncatingTheHeadIsRefusedForEveryRole() throws SQLException {
    AuditScope scope = chainWithTwoEvents();
    String delete =
        "DELETE FROM public.audit_chain WHERE environment = 'production' AND scope_type = ?"
            + " AND scope_id = ?";

    assertThat(asRuntime(scope, delete)).isEqualTo(INSUFFICIENT_PRIVILEGE);
    assertThat(
            failureOf(
                database,
                "app_migrator",
                tenant.account(),
                false,
                c -> exec(c, delete, scope.type().value(), scope.id())))
        .isEqualTo(HEAD_REFUSED);
    assertThat(
            failureOf(
                database,
                "admin",
                null,
                false,
                c -> exec(c, delete, scope.type().value(), scope.id())))
        .isEqualTo(HEAD_REFUSED);
    for (String role : List.of("app_api", "app_migrator", "admin")) {
      String expected = role.equals("app_api") ? INSUFFICIENT_PRIVILEGE : HEAD_REFUSED;
      assertThat(
              failureOf(database, role, null, false, c -> exec(c, "TRUNCATE public.audit_chain")))
          .as(role)
          .isEqualTo(expected);
    }
    assertNextAppendLeavesNoGap(scope);
  }

  @Test
  void headIsCreatedOnlyEmptyAndOnlyForTheOwnAccount() throws SQLException {
    String insert =
        "INSERT INTO public.audit_chain (environment, scope_type, scope_id, organization_id,"
            + " account_id, last_seq, last_hash) VALUES ('production', 'envelope', ?, ?, ?, ?, ?)";

    assertThat(
            failureOf(
                database,
                "app_api",
                tenant.account(),
                false,
                c ->
                    exec(
                        c,
                        insert,
                        UUID.randomUUID(),
                        tenant.organizationId(),
                        tenant.accountId(),
                        3L,
                        someHash())))
        .isEqualTo(HEAD_REFUSED);
    // Cabeça de outra conta da mesma organização: o WITH CHECK recusa.
    assertThat(
            failureOf(
                database,
                "app_api",
                tenant.account(),
                false,
                c ->
                    exec(
                        c,
                        insert,
                        UUID.randomUUID(),
                        sibling.organizationId(),
                        sibling.accountId(),
                        0L,
                        null)))
        .isEqualTo(INSUFFICIENT_PRIVILEGE);
    // Controle: a cabeça vazia da própria conta passa.
    assertThat(
            failureOf(
                database,
                "app_api",
                tenant.account(),
                false,
                c ->
                    exec(
                        c,
                        insert,
                        newEnvelope().id(),
                        tenant.organizationId(),
                        tenant.accountId(),
                        0L,
                        null)))
        .isNull();
  }

  /**
   * A cabeça de escopo envelope referencia o envelope com o mesmo tenant: envelope que não existe,
   * da conta irmã ou de outra organização é recusado pela chave estrangeira, e ninguém cria antes a
   * cabeça de um envelope alheio.
   */
  @Test
  void envelopeHeadNeedsTheEnvelopeOfTheSameAccount() throws SQLException {
    String insert =
        "INSERT INTO public.audit_chain (environment, scope_type, scope_id, organization_id,"
            + " account_id) VALUES ('production', 'envelope', ?, ?, ?)";
    UUID siblingEnvelope = AuditFixtures.envelope(database, sibling);
    Tenant stranger =
        AuditFixtures.account(database, AuditFixtures.organization(database), PRODUCTION);
    UUID strangerEnvelope = AuditFixtures.envelope(database, stranger);

    for (UUID envelope : List.of(UUID.randomUUID(), siblingEnvelope, strangerEnvelope)) {
      assertThat(
              failureOf(
                  database,
                  "app_api",
                  tenant.account(),
                  false,
                  c -> exec(c, insert, envelope, tenant.organizationId(), tenant.accountId())))
          .isEqualTo(FOREIGN_KEY);
    }
    assertThatThrownBy(
            () -> app.startChain(tenant.account(), AuditScope.envelope(UUID.randomUUID())))
        .isInstanceOfSatisfying(
            AuditRejectedException.class, e -> assertThat(e.sqlState()).isEqualTo(FOREIGN_KEY));
    // O dono do envelope cria a cabeça depois disso.
    app.startChain(sibling.account(), AuditScope.envelope(siblingEnvelope));
  }

  @Test
  void eventThatDoesNotChainIsRefused() throws SQLException {
    AuditScope scope = chainWithTwoEvents();
    List<StoredEvent> events = events(scope);
    String last = events.getLast().hash();

    // seq livre no índice único, pulando um
    assertThat(eventAttempt(scope, 4, last)).isEqualTo(NOT_CHAINED);
    // seq certo com o hash anterior errado
    assertThat(eventAttempt(scope, 3, someHash())).isEqualTo(NOT_CHAINED);
    assertThat(eventAttempt(scope, 3, events.getFirst().hash())).isEqualTo(NOT_CHAINED);
    // seq já usado, o primeiro de novo e um seq anterior
    assertThat(eventAttempt(scope, 2, events.getFirst().hash())).isEqualTo(NOT_CHAINED);
    assertThat(eventAttempt(scope, 1, null)).isEqualTo(NOT_CHAINED);
    // evento de outra conta da organização, encadeado, na cadeia desta conta (escopo org)
    assertThat(
            failureOf(
                database,
                "app_api",
                tenant.org(),
                false,
                c ->
                    insertEvent(
                        c,
                        PRODUCTION,
                        scope,
                        3,
                        sibling.organizationId(),
                        sibling.accountId(),
                        last,
                        someHash())))
        .isEqualTo(NOT_CHAINED);
    // evento sem cabeça
    assertThat(eventAttempt(AuditScope.envelope(UUID.randomUUID()), 1, null))
        .isEqualTo(NOT_CHAINED);
    assertNextAppendLeavesNoGap(scope);
  }

  /** O evento que encadeia mas não avança a cabeça é recusado no COMMIT. */
  @Test
  void eventLeftBehindTheHeadIsRefusedAtCommit() throws SQLException {
    AuditScope scope = chainWithTwoEvents();
    String last = events(scope).getLast().hash();

    String orphan =
        failureOf(
            database,
            "app_api",
            tenant.account(),
            true,
            c ->
                insertEvent(
                    c,
                    PRODUCTION,
                    scope,
                    3,
                    tenant.organizationId(),
                    tenant.accountId(),
                    last,
                    someHash()));
    assertThat(orphan).isEqualTo(NOT_COVERED);
    assertNextAppendLeavesNoGap(scope);
  }

  /**
   * Limite declarado: o evento bem encadeado com o hash errado passa no banco. O hash recalculado
   * não confere, e é isso que o verificador reprova.
   */
  @Test
  void wellChainedEventWithAWrongHashPassesTheDatabaseAndFailsTheRecalculation()
      throws SQLException {
    AuditScope scope = chainWithTwoEvents();
    String last = events(scope).getLast().hash();
    String forged = someHash();

    String result =
        failureOf(
            database,
            "app_api",
            tenant.account(),
            true,
            c -> {
              insertEvent(
                  c,
                  PRODUCTION,
                  scope,
                  3,
                  tenant.organizationId(),
                  tenant.accountId(),
                  last,
                  forged);
              exec(
                  c,
                  headUpdate("last_seq = 3, last_hash = ?"),
                  forged,
                  scope.type().value(),
                  scope.id());
            });

    assertThat(result).isNull();
    StoredEvent stored = events(scope).getLast();
    assertThat(stored.hash()).isEqualTo(forged);
    assertThat(stored.recomputedHash()).isNotEqualTo(forged);
  }

  /**
   * Tabelas temporárias com o nome das tabelas da trilha não enganam os gatilhos: o PostgreSQL
   * procura relação primeiro no {@code pg_temp}, e os gatilhos usam nomes qualificados e {@code
   * search_path} fixo.
   */
  @ParameterizedTest
  @ValueSource(strings = {"pg_temp, public", "public, pg_temp"})
  void temporaryTablesWithTheTrailNamesDoNotFoolTheTriggers(String searchPath) throws SQLException {
    AuditScope scope = chainWithTwoEvents();
    String fake = someHash();
    String fakeEvent = someHash();
    String attack =
        failureOf(
            database,
            "app_api",
            tenant.account(),
            false,
            c -> {
              exec(c, "SET LOCAL search_path = " + searchPath);
              exec(
                  c,
                  "CREATE TEMP TABLE audit_chain ON COMMIT DROP AS"
                      + " SELECT * FROM public.audit_chain WHERE false");
              exec(
                  c,
                  "INSERT INTO pg_temp.audit_chain SELECT 'production', 'envelope', ?, ?, ?, 99, ?",
                  scope.id(),
                  tenant.organizationId(),
                  tenant.accountId(),
                  fake);
              insertEvent(
                  c,
                  PRODUCTION,
                  scope,
                  100,
                  tenant.organizationId(),
                  tenant.accountId(),
                  fake,
                  someHash());
            });
    assertThat(attack).isEqualTo(NOT_CHAINED);

    String headAttack =
        failureOf(
            database,
            "app_api",
            tenant.account(),
            false,
            c -> {
              exec(c, "SET LOCAL search_path = " + searchPath);
              exec(
                  c,
                  "CREATE TEMP TABLE audit_event ON COMMIT DROP AS"
                      + " SELECT * FROM public.audit_event WHERE false");
              exec(
                  c,
                  "INSERT INTO pg_temp.audit_event (environment, scope_type, scope_id, seq,"
                      + " organization_id, account_id, prev_hash, hash, event_type, occurred_at,"
                      + " actor_type, actor_id, payload) SELECT environment, scope_type, scope_id,"
                      + " 3, organization_id, account_id, last_hash, ?, 'signer.signed', now(),"
                      + " 'operator', 'x', '{}' FROM public.audit_chain WHERE scope_id = ?",
                  fakeEvent,
                  scope.id());
              exec(
                  c,
                  "UPDATE public.audit_chain SET last_seq = 3, last_hash = ? WHERE scope_id = ?",
                  fakeEvent,
                  scope.id());
            });
    assertThat(headAttack).isEqualTo(HEAD_REFUSED);
    assertNextAppendLeavesNoGap(scope);
  }

  /**
   * Recusa do banco com a linha inteira na mensagem, como a de uma restrição violada: o append
   * registra só o motivo, o tipo e o escopo opaco, e a exceção não carrega o texto do banco.
   */
  @Test
  void refusedAppendLogsNeitherThePayloadNorTheDatabaseText() throws SQLException {
    AuditScope scope = chainWithTwoEvents();
    Map<String, Object> data = new LinkedHashMap<>();
    String cpf = LogTestData.cpf();
    String phone = LogTestData.phone();
    String email = LogTestData.email();
    data.put("cpf", cpf);
    data.put("phone", phone);
    data.put("email", email);
    data.put("nested", Map.of("name", "canary " + cpf));

    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "CREATE FUNCTION public.test_refuse_with_row() RETURNS trigger LANGUAGE plpgsql AS"
              + " $$ BEGIN RAISE EXCEPTION USING ERRCODE = 'AT003',"
              + " MESSAGE = 'refused ' || NEW::text, DETAIL = NEW.payload::text; END $$");
      statement.execute(
          "CREATE TRIGGER test_refuse_with_row BEFORE INSERT ON public.audit_event"
              + " FOR EACH ROW EXECUTE FUNCTION public.test_refuse_with_row()");
    }
    List<String> lines;
    Throwable failure;
    try (CapturedLogs captured = CapturedLogs.start()) {
      failure =
          org.assertj.core.api.Assertions.catchThrowable(
              () -> app.append(tenant.account(), actor, scope, "signer.signed", data));
      lines = captured.lines();
    } finally {
      try (Connection admin = database.admin();
          Statement statement = admin.createStatement()) {
        statement.execute("DROP TRIGGER test_refuse_with_row ON public.audit_event");
        statement.execute("DROP FUNCTION public.test_refuse_with_row()");
      }
    }

    assertThat(failure).isInstanceOf(AuditRejectedException.class);
    assertThat(((AuditRejectedException) failure).sqlState()).isEqualTo(NOT_CHAINED);
    assertThat(failure.getCause()).isNull();
    StringWriter trace = new StringWriter();
    failure.printStackTrace(new PrintWriter(trace));
    String output = String.join("", lines) + trace + failure;
    List<String> found = new ArrayList<>();
    for (String canary : List.of(cpf, phone, email, "canary")) {
      if (output.contains(canary)) {
        found.add(canary);
      }
    }
    assertThat(found).isEmpty();
    assertThat(lines)
        .anySatisfy(line ->
            assertThat(line)
                .contains("WRITE_FAILED")
                .contains("signer.signed")
                .contains(scope.opaque()));
    assertNextAppendLeavesNoGap(scope);
  }

  @Test
  void runtimeRoleCannotSwitchTheTriggersOff() throws SQLException {
    for (String role : APPEND_ROLES) {
      for (String sql :
          List.of(
              "SET session_replication_role = replica",
              "ALTER TABLE public.audit_chain DISABLE TRIGGER audit_chain_guard",
              "DROP TRIGGER audit_chain_guard ON public.audit_chain")) {
        assertThat(failureOf(database, role, null, false, c -> exec(c, sql)))
            .as(role + ": " + sql)
            .isEqualTo(INSUFFICIENT_PRIVILEGE);
      }
    }
  }

  private static String eventAttempt(AuditScope scope, long seq, String prevHash)
      throws SQLException {
    return failureOf(
        database,
        "app_api",
        tenant.account(),
        false,
        c ->
            insertEvent(
                c,
                PRODUCTION,
                scope,
                seq,
                tenant.organizationId(),
                tenant.accountId(),
                prevHash,
                someHash()));
  }

  /** Depois dos ataques, o append seguinte recebe o próximo seq e a cadeia segue íntegra. */
  private static void assertNextAppendLeavesNoGap(AuditScope scope) throws SQLException {
    int before = events(scope).size();
    AppendedEvent next = app.append(tenant.account(), actor, scope, "envelope.viewed", Map.of());
    assertThat(next.seq()).isEqualTo(before + 1);
    AuditAppendConcurrencyIT.assertChain(events(scope), before + 1);
  }

  /** Privilégios dos papéis de runtime em audit_chain, por tabela e por coluna. */
  private static List<String> headGrants(Connection admin) throws SQLException {
    List<String> grants = new ArrayList<>();
    try (Statement statement = admin.createStatement();
        var result =
            statement.executeQuery(
                """
                SELECT r || ' table ' || p
                  FROM unnest(ARRAY['app_api', 'app_worker', 'app_seal', 'app_validator']) r,
                       unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE',
                                    'REFERENCES', 'TRIGGER']) p
                 WHERE has_table_privilege(r, 'public.audit_chain', p)
                UNION ALL
                SELECT r || ' column ' || p || ' ' || a.attname
                  FROM unnest(ARRAY['app_api', 'app_worker', 'app_seal', 'app_validator']) r,
                       unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'REFERENCES']) p,
                       pg_attribute a
                 WHERE a.attrelid = 'public.audit_chain'::regclass AND a.attnum > 0
                   AND NOT a.attisdropped
                   AND has_column_privilege(r, a.attrelid, a.attnum, p)
                   AND NOT has_table_privilege(r, 'public.audit_chain', p)
                 ORDER BY 1
                """)) {
      while (result.next()) {
        grants.add(result.getString(1));
      }
    }
    return grants;
  }
}
