package io.github.okeimind.audit.verify;

import static io.github.okeimind.audit.verify.VerifyDatabase.PRODUCTION;
import static io.github.okeimind.audit.verify.VerifyDatabase.exec;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.ActorType;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.audit.AuditRejectedException;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.internal.EventHash;
import io.github.okeimind.audit.internal.HashedEvent;
import io.github.okeimind.audit.verify.TrailSource.Event;
import io.github.okeimind.audit.verify.VerifyDatabase.Tenant;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.shared.Jcs;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Cadeia gravada pelo {@code append} real e atacada pelo administrador do banco, que ignora a RLS,
 * com os gatilhos da trilha desligados: o verificador é quem reprova. Também a leitura em páginas
 * de uma cadeia grande, os números lidos do {@code jsonb}, a verificação no contexto de uma conta e
 * a exigência de transação somente leitura.
 */
@Testcontainers
class ChainVerifierIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static VerifyDatabase db;
  private static Tenant tenant;
  private static Tenant sibling;

  @BeforeAll
  static void start() throws SQLException {
    db = VerifyDatabase.start(POSTGRES);
    UUID organization = db.organization();
    tenant = db.account(organization, PRODUCTION);
    sibling = db.account(organization, PRODUCTION);
  }

  @AfterAll
  static void stop() {
    if (db != null) {
      db.close();
    }
  }

  private static AuditScope chainOfEight() throws SQLException {
    AuditScope scope = db.envelope(tenant);
    for (int i = 1; i <= 8; i++) {
      db.append(tenant, scope, Map.of("step", (long) i));
    }
    assertThat(db.chain(PRODUCTION, scope).passed()).as("controle").isTrue();
    return scope;
  }

  private static void assertFirstInvalid(ChainResult result, long seq, Reason reason) {
    assertThat(result.passed()).isFalse();
    assertThat(result.firstInvalid()).hasValueSatisfying(f -> assertThat(f.seq()).isEqualTo(seq));
    assertThat(result.findings())
        .filteredOn(f -> f.seq() == seq)
        .extracting(Finding::reason)
        .contains(reason);
  }

  private static final String WHERE_EVENT =
      " WHERE environment = 'production' AND scope_type = 'envelope' AND scope_id = ? AND seq = ?";

  enum Attack {
    DELETE,
    ALTER_CONTENT,
    INSERT_FORGED,
    SWAP,
    ALTER_ACTOR,
    ALTER_ON_BEHALF_OF,
    ALTER_TYPE
  }

  @ParameterizedTest
  @EnumSource(Attack.class)
  void administratorAttackWithoutRecalculationPointsAtTheFirstInvalidEvent(Attack attack)
      throws SQLException {
    AuditScope scope = chainOfEight();
    List<Event> original = db.events(PRODUCTION, scope);

    long expected =
        switch (attack) {
          case DELETE -> {
            db.attack(c -> exec(c, "DELETE FROM public.audit_event" + WHERE_EVENT, scope.id(), 4L));
            yield 4;
          }
          case ALTER_CONTENT -> {
            db.attack(c ->
                exec(
                    c,
                    "UPDATE public.audit_event SET payload = '{\"step\": 44}'" + WHERE_EVENT,
                    scope.id(),
                    4L));
            yield 4;
          }
          case INSERT_FORGED -> {
            Event third = original.get(2);
            db.attack(c -> {
              shift(c, scope, 4, 1);
              String hash =
                  new HashedEvent(
                          tenant.organizationId(),
                          tenant.accountId(),
                          PRODUCTION,
                          scope,
                          4,
                          third.hash(),
                          third.type(),
                          third.occurredAt(),
                          ActorType.OPERATOR,
                          third.actorId(),
                          third.onBehalfOf(),
                          Map.of("forged", true))
                      .hash();
              VerifyDatabase.insertEvent(
                  c,
                  PRODUCTION,
                  scope,
                  withPayload(third, "{\"forged\": true}"),
                  4,
                  third.hash(),
                  hash);
              return null;
            });
            yield 5;
          }
          case SWAP -> {
            db.attack(c -> {
              setSeq(c, scope, 4, 1_000_000);
              setSeq(c, scope, 5, 4);
              setSeq(c, scope, 1_000_000, 5);
              return null;
            });
            yield 4;
          }
          case ALTER_ACTOR -> {
            db.attack(c ->
                exec(
                    c,
                    "UPDATE public.audit_event SET actor_id = 'someone-else'" + WHERE_EVENT,
                    scope.id(),
                    4L));
            yield 4;
          }
          case ALTER_ON_BEHALF_OF -> {
            db.attack(c ->
                exec(
                    c,
                    "UPDATE public.audit_event SET on_behalf_of = NULL" + WHERE_EVENT,
                    scope.id(),
                    4L));
            yield 4;
          }
          case ALTER_TYPE -> {
            db.attack(c ->
                exec(
                    c,
                    "UPDATE public.audit_event SET event_type = 'signer.signed'" + WHERE_EVENT,
                    scope.id(),
                    4L));
            yield 4;
          }
        };

    Reason reason =
        switch (attack) {
          case DELETE -> Reason.SEQ_GAP;
          case INSERT_FORGED, SWAP -> Reason.PREV_HASH_MISMATCH;
          default -> Reason.HASH_MISMATCH;
        };
    assertFirstInvalid(db.chain(PRODUCTION, scope), expected, reason);
    // A verificação do ambiente inteiro aponta o mesmo evento
    VerificationReport report = db.verify(PRODUCTION);
    assertThat(report.passed()).isFalse();
    assertThat(report.scope(scope).orElseThrow().firstInvalid().orElseThrow().seq())
        .isEqualTo(expected);
  }

  private static void shift(Connection c, AuditScope scope, long from, long by)
      throws SQLException {
    exec(
        c,
        "UPDATE public.audit_event SET seq = seq + 1000000 WHERE environment = 'production'"
            + " AND scope_type = 'envelope' AND scope_id = ? AND seq >= ?",
        scope.id(),
        from);
    exec(
        c,
        "UPDATE public.audit_event SET seq = seq - 1000000 + ? WHERE environment = 'production'"
            + " AND scope_type = 'envelope' AND scope_id = ? AND seq >= 1000000",
        by,
        scope.id());
    exec(
        c,
        "UPDATE public.audit_chain SET last_seq = last_seq + ? WHERE environment = 'production'"
            + " AND scope_type = 'envelope' AND scope_id = ?",
        by,
        scope.id());
  }

  private static void setSeq(Connection c, AuditScope scope, long from, long to)
      throws SQLException {
    exec(c, "UPDATE public.audit_event SET seq = ?" + WHERE_EVENT, to, scope.id(), from);
  }

  private static Event withPayload(Event event, String payload) {
    return MemoryAnchor.withPayload(event, payload);
  }

  @Test
  void headAdvancedWithoutEventsIsASeqGapAfterTheLastRealEvent() throws SQLException {
    AuditScope scope = chainOfEight();
    db.attack(c ->
        exec(
            c,
            "UPDATE public.audit_chain SET last_seq = last_seq + 5 WHERE scope_id = ?",
            scope.id()));

    assertFirstInvalid(db.chain(PRODUCTION, scope), 9, Reason.SEQ_GAP);
  }

  @Test
  void headWithAnotherHashIsAHeadMismatch() throws SQLException {
    AuditScope scope = chainOfEight();
    db.attack(c ->
        exec(
            c,
            "UPDATE public.audit_chain SET last_hash = ? WHERE scope_id = ?",
            "ab".repeat(32),
            scope.id()));

    assertFirstInvalid(db.chain(PRODUCTION, scope), 8, Reason.HEAD_MISMATCH);
  }

  /**
   * O administrador move eventos e cabeça de um escopo para a conta irmã. No contexto da conta
   * nova, pela RLS do {@code app_api}, a cadeia reprova; o escopo não movido passa no contexto da
   * própria conta. Os eventos são de operador, e o {@code on_behalf_of} muda junto com a conta: é o
   * caso seguinte que mostra que a conta sozinha basta para reprovar.
   */
  @Test
  void scopeMovedToAnotherAccountFailsInTheNewAccountContext() throws SQLException {
    AuditScope moved = chainOfEight();
    AuditScope kept = chainOfEight();
    db.attack(c -> {
      exec(
          c,
          "UPDATE public.audit_event SET account_id = ?, on_behalf_of = ? WHERE scope_id = ?",
          sibling.accountId(),
          sibling.accountId(),
          moved.id());
      exec(
          c,
          "UPDATE public.audit_chain SET account_id = ? WHERE scope_id = ?",
          sibling.accountId(),
          moved.id());
      return null;
    });

    ChainResult inNewAccount = chainAsApi(sibling.account(), moved);
    assertThat(inNewAccount.lastSeq()).isEqualTo(8);
    assertFirstInvalid(inNewAccount, 1, Reason.HASH_MISMATCH);
    assertThat(chainAsApi(tenant.account(), kept).passed()).isTrue();
    assertThat(chainAsApi(tenant.account(), kept).lastSeq()).isEqualTo(8);
  }

  /**
   * Eventos gravados pela credencial da própria conta não têm {@code on_behalf_of}. Movidos para a
   * conta irmã, a única coluna que muda é a da conta, e a cadeia reprova porque ela está no corpo
   * hasheado. Antes do ataque, a mesma cadeia passa na conta de origem.
   */
  @ParameterizedTest(name = "relógio em {0}")
  @ValueSource(
      strings = {"2026-12-19T10:00:00Z", "2026-12-19T10:00:00.500Z", "2026-12-19T10:00:00.123456Z"})
  void scopeOfTheAccountCredentialMovedToAnotherAccountFailsByTheAccountAlone(String start)
      throws SQLException {
    db.clock.set(Instant.parse(start));
    AuditScope moved = db.envelope(tenant);
    AuditActor credential = AuditActor.credential(UUID.randomUUID(), tenant.accountId());
    for (long i = 1; i <= 3; i++) {
      db.append(tenant, credential, moved, Map.of("n", i));
    }
    ChainResult before = chainAsApi(tenant.account(), moved);
    assertThat(before.passed()).isTrue();
    assertThat(before.lastSeq()).isEqualTo(3);
    db.attack(c -> {
      exec(
          c,
          "UPDATE public.audit_chain SET account_id = ? WHERE scope_id = ?",
          sibling.accountId(),
          moved.id());
      int events =
          exec(
              c,
              "UPDATE public.audit_event SET account_id = ?"
                  + " WHERE scope_id = ? AND on_behalf_of IS NULL",
              sibling.accountId(),
              moved.id());
      assertThat(events).as("nenhum evento tem on_behalf_of").isEqualTo(3);
      return null;
    });

    ChainResult inNewAccount = chainAsApi(sibling.account(), moved);
    assertThat(inNewAccount.lastSeq()).isEqualTo(3);
    assertFirstInvalid(inNewAccount, 1, Reason.HASH_MISMATCH);
  }

  /** Cadeia vista pelo {@code app_api} com o contexto da conta, numa transação de leitura. */
  private static ChainResult chainAsApi(TenantScope context, AuditScope scope) throws SQLException {
    try (Connection api = db.database.connectAs("app_api")) {
      api.setAutoCommit(false);
      api.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
      api.setReadOnly(true);
      try {
        openContext(api, context);
        return ChainVerifier.over(api, VerifierOptions.defaults(), db.clock)
            .verify(PRODUCTION, scope);
      } finally {
        api.rollback();
      }
    }
  }

  private static void openContext(Connection connection, TenantScope scope) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT public.open_tenant_context(?, ?, ?, ?)")) {
      statement.setString(1, scope.level() == TenantScope.Level.ORG ? "org" : "account");
      statement.setString(2, scope.environment());
      statement.setObject(3, scope.organizationId());
      statement.setObject(4, scope.accountId(), Types.OTHER);
      statement.execute();
    }
  }

  @Test
  void accountContextSeesOnlyItsOwnChainsAndCannotReadTheAnchor() throws SQLException {
    AuditScope own = chainOfEight();

    ChainResult fromSibling = chainAsApi(sibling.account(), own);
    assertThat(fromSibling.lastSeq()).isZero();

    try (Connection api = db.database.connectAs("app_api")) {
      api.setAutoCommit(false);
      api.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
      api.setReadOnly(true);
      openContext(api, tenant.account());
      assertThatThrownBy(() ->
              AuditVerifier.over(api, VerifierOptions.defaults(), db.clock)
                  .verify(PRODUCTION, ScopeSelection.of(List.of(own))))
          .isInstanceOfSatisfying(
              AuditVerificationException.class, e -> assertThat(e.sqlState()).isEqualTo("42501"));
      api.rollback();
    }
  }

  @Test
  void noRuntimeRoleBypassesRowLevelSecurity() throws SQLException {
    try (Connection admin = db.database.admin();
        Statement statement = admin.createStatement();
        ResultSet row =
            statement.executeQuery(
                "SELECT rolname, rolbypassrls FROM pg_roles WHERE rolname IN ('app_api',"
                    + " 'app_worker', 'app_seal', 'app_validator') OR rolname LIKE '%audit%'"
                    + " OR rolname LIKE '%verif%' ORDER BY rolname")) {
      List<String> roles = new ArrayList<>();
      while (row.next()) {
        assertThat(row.getBoolean(2)).as(row.getString(1)).isFalse();
        roles.add(row.getString(1));
      }
      // Lista fixa: os quatro papéis de runtime e nenhum papel de leitura de auditoria
      assertThat(roles).containsExactly("app_api", "app_seal", "app_validator", "app_worker");
    }
  }

  @Test
  void connectionOutsideAReadOnlyTransactionIsRefused() throws SQLException {
    try (Connection admin = db.database.admin()) {
      assertThatThrownBy(() -> ChainVerifier.over(admin, VerifierOptions.defaults(), db.clock))
          .isInstanceOfSatisfying(
              AuditVerificationException.class,
              e ->
                  assertThat(e.failure())
                      .isEqualTo(AuditVerificationException.Failure.CONNECTION_NOT_READ_ONLY));
      admin.setAutoCommit(false);
      assertThatThrownBy(() -> AuditVerifier.over(admin, VerifierOptions.defaults(), db.clock))
          .isInstanceOf(AuditVerificationException.class)
          .hasMessage("audit verification failed: CONNECTION_NOT_READ_ONLY");
      admin.rollback();
    }
  }

  /**
   * Sem instantâneo só, um {@code append} gravado durante a leitura faria a cadeia íntegra sair com
   * {@code SEQ_GAP}: a conexão em {@code READ COMMITTED} e a em autocommit com o padrão somente
   * leitura são recusadas antes de qualquer leitura da trilha.
   */
  @Test
  void connectionWithoutASingleSnapshotIsRefused() throws SQLException {
    try (Connection admin = db.database.admin()) {
      admin.setAutoCommit(false);
      admin.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
      admin.setReadOnly(true);
      assertThatThrownBy(() -> ChainVerifier.over(admin, VerifierOptions.defaults(), db.clock))
          .isInstanceOfSatisfying(
              AuditVerificationException.class,
              e ->
                  assertThat(e.failure())
                      .isEqualTo(AuditVerificationException.Failure.CONNECTION_WITHOUT_SNAPSHOT));
      admin.rollback();
    }
    try (Connection admin = db.database.admin()) {
      try (Statement statement = admin.createStatement()) {
        statement.execute("SET default_transaction_read_only = on");
        statement.execute("SET default_transaction_isolation = 'repeatable read'");
      }
      assertThat(admin.getAutoCommit()).isTrue();
      assertThatThrownBy(() -> AuditVerifier.over(admin, VerifierOptions.defaults(), db.clock))
          .isInstanceOf(AuditVerificationException.class)
          .hasMessage("audit verification failed: CONNECTION_WITHOUT_SNAPSHOT");
    }
    try (Connection admin = db.database.admin()) {
      admin.setAutoCommit(false);
      admin.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
      admin.setReadOnly(true);
      assertThat(ChainVerifier.over(admin, VerifierOptions.defaults(), db.clock)).isNotNull();
      admin.rollback();
    }
  }

  /**
   * Um {@code append} real gravado entre a última página de eventos e a leitura da cabeça: com o
   * instantâneo do {@code REPEATABLE READ}, a cadeia íntegra passa, com os 8 eventos do começo da
   * leitura.
   */
  @Test
  void appendDuringTheVerificationIsNotSeenAndTheIntactChainPasses() throws SQLException {
    AuditScope scope = chainOfEight();
    java.util.concurrent.atomic.AtomicBoolean fired =
        new java.util.concurrent.atomic.AtomicBoolean();

    ChainResult result =
        db.readOnly(connection -> {
          TrailSource racing =
              new DelegatingSource(
                  JdbcTrailSource.readOnly(connection, VerifierOptions.defaults())) {
                @Override
                public java.util.Optional<Head> head(String environment, AuditScope target) {
                  if (fired.compareAndSet(false, true)) {
                    db.append(tenant, scope, Map.of("concurrent", 1L));
                  }
                  return super.head(environment, target);
                }
              };
          return new ChainVerifier(racing, VerifierOptions.defaults(), db.clock)
              .verify(PRODUCTION, scope);
        });

    assertThat(fired).isTrue();
    assertThat(result.passed()).isTrue();
    assertThat(result.lastSeq()).isEqualTo(8);
    assertThat(db.chain(PRODUCTION, scope).lastSeq()).isEqualTo(9);
  }

  /**
   * Números inteiros e decimais do {@code data}, lidos de volta do {@code jsonb} (que os guarda
   * como {@code numeric}), não mudam o hash.
   */
  @Test
  void numbersReadBackFromTheJsonbKeepTheHash() throws SQLException {
    AuditScope scope = db.envelope(tenant);
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("one", 1L);
    data.put("one_point_zero", 1.0);
    data.put("big", 1.0e21);
    data.put("tiny", 5e-324);
    data.put("text", "😀 á linha fim");
    db.append(tenant, scope, data);
    db.append(tenant, scope, Map.of("max_safe", 9_007_199_254_740_991L));

    Event first = db.events(PRODUCTION, scope).getFirst();
    assertThat(first.payload()).isNotEqualTo(Jcs.canonicalString(data));
    assertThat(db.chain(PRODUCTION, scope).passed()).isTrue();
  }

  /**
   * O {@code append} grava só o payload que o verificador lê de volta: com 499 e 500 níveis de
   * aninhamento, grava e a cadeia passa; com 501, recusa com {@code INVALID_EVENT} antes do SQL, e
   * nada é gravado.
   */
  @ParameterizedTest(name = "{0} níveis")
  @ValueSource(ints = {499, 500, 501})
  void appendRefusesAPayloadTheVerifierCannotRead(int depth) throws SQLException {
    AuditScope scope = db.envelope(tenant);
    db.append(tenant, scope, Map.of("first", true));
    Map<String, Object> data = Map.of("leaf", 1L);
    for (int i = 1; i < depth; i++) {
      data = Map.of("n", data);
    }
    Map<String, Object> payload = data;

    if (depth <= Jcs.MAX_NESTING_DEPTH) {
      db.append(tenant, scope, payload);
      ChainResult result = db.chain(PRODUCTION, scope);
      assertThat(result.passed()).isTrue();
      assertThat(result.lastSeq()).isEqualTo(2);
    } else {
      assertThatThrownBy(() -> db.append(tenant, scope, payload))
          .isInstanceOfSatisfying(
              AuditRejectedException.class,
              e -> assertThat(e.reason()).isEqualTo(AuditRejectedException.Reason.INVALID_EVENT));
      assertThat(db.chain(PRODUCTION, scope).lastSeq()).isEqualTo(1);
    }
  }

  /**
   * 20.000 eventos num escopo, lidos em páginas de 500: o relatório é o mesmo da leitura em uma
   * página, e o número de consultas de eventos é o esperado para o tamanho da página. A duração não
   * é critério.
   */
  @Test
  void bigChainIsReadInPagesWithTheSameReportAsOnePage() throws SQLException {
    AuditScope scope = db.envelope(tenant);
    bulkChain(scope, 20_000);
    db.checkpoint(PRODUCTION);

    AtomicInteger pagedQueries = new AtomicInteger();
    AtomicInteger largestPage = new AtomicInteger();
    VerifierOptions paged = VerifierOptions.defaults().withPageSize(500);
    VerificationReport inPages =
        db.readOnly(connection ->
            new AuditVerifier(
                    counting(
                        JdbcTrailSource.readOnly(connection, paged),
                        scope,
                        pagedQueries,
                        largestPage),
                    paged,
                    db.clock)
                .verify(PRODUCTION, ScopeSelection.of(List.of(scope))));
    AtomicInteger wholeQueries = new AtomicInteger();
    VerifierOptions whole = VerifierOptions.defaults().withPageSize(50_000);
    VerificationReport inOnePage =
        db.readOnly(connection ->
            new AuditVerifier(
                    counting(
                        JdbcTrailSource.readOnly(connection, whole),
                        scope,
                        wholeQueries,
                        new AtomicInteger()),
                    whole,
                    db.clock)
                .verify(PRODUCTION, ScopeSelection.of(List.of(scope))));

    ScopeResult result = inPages.scope(scope).orElseThrow();
    assertThat(result.passed()).isTrue();
    assertThat(result.count(EventStatus.APPROVED)).isEqualTo(20_000);
    assertThat(inPages.scope(scope)).isEqualTo(inOnePage.scope(scope));
    assertThat(pagedQueries.get()).isEqualTo(20_000 / 500 + 1);
    assertThat(wholeQueries.get()).isEqualTo(1);
    assertThat(largestPage.get()).isEqualTo(500);
  }

  /** Fonte que conta as consultas de eventos do escopo e guarda a maior página. */
  private static TrailSource counting(
      TrailSource source, AuditScope target, AtomicInteger queries, AtomicInteger largest) {
    return new DelegatingSource(source) {
      @Override
      public List<Event> events(String environment, AuditScope scope, long afterSeq, int limit) {
        List<Event> page = super.events(environment, scope, afterSeq, limit);
        if (scope.equals(target)) {
          queries.incrementAndGet();
        }
        largest.accumulateAndGet(page.size(), Math::max);
        return page;
      }
    };
  }

  /** Cadeia grande gravada em lote pelo administrador, com os hashes do mesmo cálculo. */
  private static void bulkChain(AuditScope scope, int count) throws SQLException {
    Instant at = Instant.parse("2026-12-19T09:00:00Z");
    db.attack(c -> {
      String previous = null;
      try (PreparedStatement insert =
          c.prepareStatement(
              "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
                  + " organization_id, account_id, prev_hash, hash, event_type, occurred_at,"
                  + " actor_type, actor_id, payload) VALUES ('production', 'envelope', ?, ?,"
                  + " ?, ?, ?, ?, 'signer.viewed', ?, 'operator', 'op-bulk', ?::jsonb)")) {
        for (int i = 1; i <= count; i++) {
          Instant occurred = at.plusMillis(i).truncatedTo(ChronoUnit.MILLIS);
          Map<String, @Nullable Object> data = Map.of("n", (long) i);
          String hash =
              EventHash.of(
                  new HashedEvent(
                      tenant.organizationId(),
                      tenant.accountId(),
                      PRODUCTION,
                      scope,
                      i,
                      previous,
                      "signer.viewed",
                      occurred,
                      ActorType.OPERATOR,
                      "op-bulk",
                      null,
                      data));
          insert.setObject(1, scope.id());
          insert.setLong(2, i);
          insert.setObject(3, tenant.organizationId());
          insert.setObject(4, tenant.accountId());
          insert.setString(5, previous);
          insert.setString(6, hash);
          insert.setTimestamp(7, Timestamp.from(occurred));
          insert.setString(8, Jcs.canonicalString(data));
          insert.addBatch();
          if (i % 1000 == 0) {
            insert.executeBatch();
          }
          previous = hash;
        }
        insert.executeBatch();
      }
      exec(
          c,
          "UPDATE public.audit_chain SET last_seq = ?, last_hash = ? WHERE scope_id = ?",
          (long) count,
          previous,
          scope.id());
      return null;
    });
    List<Event> sample = new ArrayList<>(db.events(PRODUCTION, scope).subList(0, 1));
    assertThat(sample.getFirst().seq()).isEqualTo(1);
  }
}
