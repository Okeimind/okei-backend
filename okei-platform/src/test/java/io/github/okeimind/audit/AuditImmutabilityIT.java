package io.github.okeimind.audit;

import static io.github.okeimind.audit.AuditFixtures.PRODUCTION;
import static io.github.okeimind.audit.AuditFixtures.SANDBOX;
import static io.github.okeimind.audit.AuditFixtures.exec;
import static io.github.okeimind.audit.AuditFixtures.failureOf;
import static io.github.okeimind.audit.AuditFixtures.insertEvent;
import static io.github.okeimind.audit.AuditFixtures.someHash;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.AuditFixtures.Tenant;
import io.github.okeimind.db.MigratedPostgres;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Esquema da trilha e imutabilidade de {@code audit_event}: colunas e chaves por lista fixa, o
 * {@code environment} no checkpoint e na folha, os grants dos papéis de runtime e os ataques de
 * alteração, remoção e desligamento do gatilho, cada um pelo papel real com SQL direto.
 *
 * <p>Limite declarado: o dono das tabelas ({@code app_migrator}) consegue desligar o gatilho. Esse
 * atacante é o da âncora; a detecção é do verificador e da WORM.
 */
@Testcontainers
class AuditImmutabilityIT {

  private static final List<String> RUNTIME_ROLES =
      List.of("app_api", "app_worker", "app_seal", "app_validator");
  private static final String IMMUTABLE = "AT001";
  private static final String INSUFFICIENT_PRIVILEGE = "42501";

  /** Colunas de cada tabela da trilha: nome, tipo e {@code null} quando aceita nulo. */
  private static final Map<String, List<String>> COLUMNS =
      Map.of(
          "audit_chain",
          List.of(
              "environment text",
              "scope_type text",
              "scope_id uuid",
              "organization_id uuid",
              "account_id uuid null",
              "last_seq bigint",
              "last_hash text null",
              "envelope_id uuid null"),
          "audit_event",
          List.of(
              "environment text",
              "scope_type text",
              "scope_id uuid",
              "seq bigint",
              "organization_id uuid",
              "account_id uuid null",
              "prev_hash text null",
              "hash text",
              "event_type text",
              "occurred_at timestamp with time zone",
              "actor_type text",
              "actor_id text",
              "on_behalf_of uuid null",
              "payload jsonb"),
          "audit_checkpoint",
          List.of(
              "environment text",
              "id bigint",
              "created_at timestamp with time zone",
              "leaf_count integer",
              "merkle_root text",
              "prev_checkpoint_hash text null",
              "checkpoint_hash text",
              "tsa_token bytea",
              "tsa_gen_time timestamp with time zone",
              "worm_key text",
              "worm_version_id text"),
          "audit_checkpoint_leaf",
          List.of(
              "environment text",
              "checkpoint_id bigint",
              "leaf_index integer",
              "scope_type text",
              "scope_id uuid",
              "seq bigint",
              "head_hash text",
              "proof text[]"));

  /** Índices únicos das tabelas da trilha, com as colunas na ordem. */
  private static final List<String> UNIQUE_INDEXES =
      List.of(
          "audit_anchor_halt audit_anchor_halt_pkey (environment, id) primary",
          "audit_anchor_halt_ack audit_anchor_halt_ack_pkey (environment, halt_id) primary",
          "audit_chain audit_chain_pkey (environment, scope_type, scope_id) primary",
          "audit_checkpoint audit_checkpoint_pkey (environment, id) primary",
          "audit_checkpoint_leaf audit_checkpoint_leaf_pkey (environment, checkpoint_id,"
              + " leaf_index) primary",
          "audit_checkpoint_leaf audit_checkpoint_leaf_scope_key (environment, checkpoint_id,"
              + " scope_type, scope_id)",
          "audit_event audit_event_pkey (environment, scope_type, scope_id, seq) primary");

  /** Privilégios dos papéis de runtime em audit_event e nos checkpoints. Lista fixa. */
  private static final List<String> EVENT_AND_CHECKPOINT_GRANTS =
      List.of(
          "app_api audit_event INSERT",
          "app_api audit_event SELECT",
          "app_seal audit_event INSERT",
          "app_seal audit_event SELECT",
          "app_worker audit_checkpoint INSERT",
          "app_worker audit_checkpoint SELECT",
          "app_worker audit_checkpoint_leaf INSERT",
          "app_worker audit_checkpoint_leaf SELECT",
          "app_worker audit_event INSERT",
          "app_worker audit_event SELECT");

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static Tenant tenant;
  private static AuditScope scope;

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    tenant = AuditFixtures.account(database, AuditFixtures.organization(database), PRODUCTION);
    scope = AuditScope.envelope(AuditFixtures.envelope(database, tenant));
    String first = someHash();
    String result =
        failureOf(
            database,
            "app_api",
            tenant.account(),
            true,
            c -> {
              exec(
                  c,
                  "INSERT INTO public.audit_chain (environment, scope_type, scope_id,"
                      + " organization_id, account_id) VALUES ('production', 'envelope', ?, ?, ?)",
                  scope.id(),
                  tenant.organizationId(),
                  tenant.accountId());
              insertEvent(
                  c,
                  PRODUCTION,
                  scope,
                  1,
                  tenant.organizationId(),
                  tenant.accountId(),
                  null,
                  first);
              exec(
                  c,
                  "UPDATE public.audit_chain SET last_seq = 1, last_hash = ? WHERE scope_id = ?",
                  first,
                  scope.id());
            });
    assertThat(result).isNull();
  }

  // Esquema

  @Test
  void trailTablesHaveTheFixedColumns() throws SQLException {
    try (Connection admin = database.admin()) {
      for (Map.Entry<String, List<String>> table : COLUMNS.entrySet()) {
        assertThat(columns(admin, table.getKey()))
            .as(table.getKey())
            .containsExactlyElementsOf(table.getValue());
      }
    }
  }

  @Test
  void trailTablesHaveTheFixedUniqueIndexes() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  """
                  SELECT t.relname || ' ' || i.relname || ' ('
                         || (SELECT string_agg(a.attname, ', ' ORDER BY k.position)
                               FROM unnest(x.indkey) WITH ORDINALITY AS k(attnum, position)
                               JOIN pg_attribute a
                                 ON a.attrelid = t.oid AND a.attnum = k.attnum)
                         || ')' || CASE WHEN x.indisprimary THEN ' primary' ELSE '' END
                    FROM pg_index x
                    JOIN pg_class i ON i.oid = x.indexrelid
                    JOIN pg_class t ON t.oid = x.indrelid
                   WHERE x.indisunique AND t.relname LIKE 'audit\\_%'
                   ORDER BY 1
                  """))
          .containsExactlyElementsOf(UNIQUE_INDEXES);
    }
  }

  /** O tipo de escopo é um dos três da lista, nas duas tabelas de tenant da trilha. */
  @Test
  void scopeTypeIsOneOfTheFixedList() throws SQLException {
    for (String type : List.of("contract", "Envelope", "")) {
      assertThat(
              failureOf(
                  database,
                  "admin",
                  null,
                  false,
                  c ->
                      exec(
                          c,
                          "INSERT INTO public.audit_chain (environment, scope_type, scope_id,"
                              + " organization_id, account_id) VALUES ('production', ?, ?, ?, ?)",
                          type,
                          UUID.randomUUID(),
                          tenant.organizationId(),
                          tenant.accountId())))
          .as(type)
          .isEqualTo("23514");
    }
    for (String type : List.of("envelope", "account", "organization")) {
      UUID id =
          switch (type) {
            case "account" -> tenant.accountId();
            case "organization" -> tenant.organizationId();
            default -> AuditFixtures.envelope(database, tenant);
          };
      UUID account = type.equals("organization") ? null : tenant.accountId();
      assertThat(
              failureOf(
                  database,
                  "admin",
                  null,
                  false,
                  c ->
                      exec(
                          c,
                          "INSERT INTO public.audit_chain (environment, scope_type, scope_id,"
                              + " organization_id, account_id) VALUES ('production', ?, ?, ?, ?)",
                          type,
                          id,
                          tenant.organizationId(),
                          account)))
          .as(type)
          .isNull();
    }
  }

  /** A folha que aponta o checkpoint do outro ambiente é recusada pela chave estrangeira. */
  @Test
  void leafCannotPointToACheckpointOfTheOtherEnvironment() throws SQLException {
    String checkpoint =
        "INSERT INTO public.audit_checkpoint (environment, id, created_at, leaf_count,"
            + " merkle_root, prev_checkpoint_hash, checkpoint_hash, tsa_token, tsa_gen_time,"
            + " worm_key, worm_version_id) VALUES (?, 1, now(), 1, ?, NULL, ?, '\\x00', now(),"
            + " 'checkpoints/1', 'v1')";
    String leaf =
        "INSERT INTO public.audit_checkpoint_leaf (environment, checkpoint_id, leaf_index,"
            + " scope_type, scope_id, seq, head_hash, proof)"
            + " VALUES (?, 1, 0, 'envelope', ?, 1, ?, '{}')";

    assertThat(
            failureOf(
                database,
                "admin",
                null,
                false,
                c -> {
                  exec(c, checkpoint, PRODUCTION, someHash(), someHash());
                  exec(c, leaf, SANDBOX, scope.id(), someHash());
                }))
        .isEqualTo("23503");
    assertThat(
            failureOf(
                database,
                "admin",
                null,
                false,
                c -> {
                  exec(c, checkpoint, PRODUCTION, someHash(), someHash());
                  exec(c, checkpoint, SANDBOX, someHash(), someHash());
                  exec(c, leaf, PRODUCTION, scope.id(), someHash());
                  exec(c, leaf, SANDBOX, scope.id(), someHash());
                }))
        .as("control: one checkpoint 1 per environment, each with its own leaf")
        .isNull();
  }

  @Test
  void runtimeRolesOnlyInsertAndReadEventsAndOnlyTheWorkerInsertsAndReadsCheckpoints()
      throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(eventAndCheckpointGrants(admin))
          .containsExactlyInAnyOrderElementsOf(EVENT_AND_CHECKPOINT_GRANTS);
    }
  }

  // Ataques

  private static final String UPDATE_EVENT =
      "UPDATE public.audit_event SET event_type = 'signer.refused' WHERE scope_id = ?";
  private static final String DELETE_EVENT = "DELETE FROM public.audit_event WHERE scope_id = ?";

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void runtimeRoleCannotUpdateDeleteOrTruncateEvents(String role) throws SQLException {
    for (String sql : List.of(UPDATE_EVENT, DELETE_EVENT)) {
      assertThat(failureOf(database, role, tenant.account(), false, c -> exec(c, sql, scope.id())))
          .as(sql)
          .isEqualTo(INSUFFICIENT_PRIVILEGE);
      // Com o privilégio concedido numa transação desfeita, o gatilho recusa.
      assertThat(
              failureOf(
                  database,
                  "admin",
                  null,
                  false,
                  c -> {
                    exec(c, "GRANT UPDATE, DELETE ON public.audit_event TO " + role);
                    exec(c, "SET LOCAL ROLE " + role);
                    AuditFixtures.openContext(c, tenant.account());
                    exec(c, sql, scope.id());
                  }))
          .as(sql + " with the privilege")
          .isEqualTo(IMMUTABLE);
    }
    assertThat(failureOf(database, role, null, false, c -> exec(c, "TRUNCATE public.audit_event")))
        .isEqualTo(INSUFFICIENT_PRIVILEGE);
    assertThat(
            failureOf(
                database,
                role,
                tenant.account(),
                false,
                c -> exec(c, upsert(), scope.id(), tenant.organizationId(), tenant.accountId())))
        .isEqualTo(INSUFFICIENT_PRIVILEGE);
    assertEventUnchanged();
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_migrator", "admin"})
  void ownerAndAdministratorCannotUpdateDeleteOrTruncateEvents(String role) throws SQLException {
    // O dono não ignora a RLS forçada: abre o contexto da conta para enxergar a linha.
    var context = role.equals("admin") ? null : tenant.account();
    assertThat(failureOf(database, role, context, false, c -> exec(c, UPDATE_EVENT, scope.id())))
        .isEqualTo(IMMUTABLE);
    assertThat(failureOf(database, role, context, false, c -> exec(c, DELETE_EVENT, scope.id())))
        .isEqualTo(IMMUTABLE);
    assertThat(failureOf(database, role, null, false, c -> exec(c, "TRUNCATE public.audit_event")))
        .isEqualTo(IMMUTABLE);
    // O ON CONFLICT DO UPDATE para no gatilho de encadeamento; sem ele, no de imutabilidade.
    assertThat(
            failureOf(
                database,
                role,
                context,
                false,
                c -> exec(c, upsert(), scope.id(), tenant.organizationId(), tenant.accountId())))
        .isEqualTo("AT003");
    assertThat(
            failureOf(
                database,
                role,
                context,
                false,
                c -> {
                  exec(c, "ALTER TABLE public.audit_event DISABLE TRIGGER audit_event_chains");
                  exec(c, upsert(), scope.id(), tenant.organizationId(), tenant.accountId());
                }))
        .isEqualTo(IMMUTABLE);
    assertEventUnchanged();
  }

  @ParameterizedTest
  @ValueSource(strings = {"app_api", "app_worker", "app_seal"})
  void runtimeRoleCannotSwitchTheImmutabilityTriggerOff(String role) throws SQLException {
    for (String sql :
        List.of(
            "SET session_replication_role = replica",
            "ALTER TABLE public.audit_event DISABLE TRIGGER audit_event_immutable",
            "ALTER TABLE public.audit_event DISABLE TRIGGER ALL",
            "DROP TRIGGER audit_event_immutable ON public.audit_event")) {
      assertThat(failureOf(database, role, null, false, c -> exec(c, sql)))
          .as(sql)
          .isEqualTo(INSUFFICIENT_PRIVILEGE);
    }
  }

  /** Limite declarado: com a credencial do dono, o gatilho é desligado e a alteração passa. */
  @Test
  void ownerCanSwitchTheTriggerOffWhichIsTheDeclaredLimit() throws SQLException {
    assertThat(
            failureOf(
                database,
                "app_migrator",
                tenant.account(),
                false,
                c -> {
                  exec(c, "ALTER TABLE public.audit_event DISABLE TRIGGER audit_event_immutable");
                  assertThat(exec(c, UPDATE_EVENT, scope.id())).isEqualTo(1);
                }))
        .isNull();
    assertEventUnchanged();
  }

  private static String upsert() {
    return "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
        + " organization_id, account_id, prev_hash, hash, event_type, occurred_at, actor_type,"
        + " actor_id, payload) VALUES ('production', 'envelope', ?, 1, ?, ?, NULL, '"
        + someHash()
        + "', 'signer.signed', now(), 'operator', 'x', '{}')"
        + " ON CONFLICT (environment, scope_type, scope_id, seq)"
        + " DO UPDATE SET event_type = 'signer.refused'";
  }

  private static void assertEventUnchanged() throws SQLException {
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT seq || ' ' || event_type FROM public.audit_event WHERE scope_id = '"
                      + scope.id()
                      + "'"))
          .containsExactly("1 signer.signed");
    }
  }

  private static List<String> columns(Connection admin, String table) throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "SELECT a.attname || ' ' || format_type(a.atttypid, a.atttypmod)"
                + " || CASE WHEN a.attnotnull THEN '' ELSE ' null' END"
                + " FROM pg_attribute a WHERE a.attrelid = ('public.' || ?)::regclass"
                + " AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum")) {
      statement.setString(1, table);
      return strings(statement);
    }
  }

  private static List<String> eventAndCheckpointGrants(Connection admin) throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            """
            SELECT r || ' ' || t || ' ' || p
              FROM unnest(?::text[]) r,
                   unnest(ARRAY['audit_event', 'audit_checkpoint', 'audit_checkpoint_leaf']) t,
                   unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE',
                                'REFERENCES', 'TRIGGER']) p
             WHERE CASE WHEN p IN ('SELECT', 'INSERT', 'UPDATE', 'REFERENCES')
                        THEN has_any_column_privilege(r, 'public.' || t, p)
                        ELSE has_table_privilege(r, 'public.' || t, p)
                   END
             ORDER BY 1
            """)) {
      statement.setArray(1, admin.createArrayOf("text", RUNTIME_ROLES.toArray()));
      return strings(statement);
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
