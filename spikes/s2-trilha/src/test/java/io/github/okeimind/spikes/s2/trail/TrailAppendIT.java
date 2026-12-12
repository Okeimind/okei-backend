package io.github.okeimind.spikes.s2.trail;

import static io.github.okeimind.spikes.s2.TestEvents.newEnvelopeScope;
import static io.github.okeimind.spikes.s2.TestEvents.newTenant;
import static io.github.okeimind.spikes.s2.TestEvents.siblingOf;
import static io.github.okeimind.spikes.s2.TestEvents.signedData;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.spikes.s2.SimulatedClock;
import io.github.okeimind.spikes.s2.TrailDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Append encadeado sob a RLS de tenant, com o papel {@code app_api}: isolamento, apêndices
 * concorrentes no mesmo escopo, rollback, escopos independentes e relógio injetado.
 */
class TrailAppendIT {

  private static final Instant START = Instant.parse("2026-12-07T17:03:22.418Z");

  private static TrailDatabase db;
  private static SimulatedClock clock;
  private static AuditTrail trail;

  @BeforeAll
  static void setUp() {
    db = TrailDatabase.shared();
    clock = new SimulatedClock(START);
    trail = new AuditTrail(clock);
  }

  private static void openScope(TenantRef tenant, String scope) throws SQLException {
    try (Connection connection = db.apiTransaction(tenant)) {
      trail.openScope(connection, tenant, scope);
      connection.commit();
    }
  }

  private static AuditEvent appendCommitted(TenantRef tenant, String scope, long n)
      throws SQLException {
    try (Connection connection = db.apiTransaction(tenant)) {
      AuditEvent event = trail.append(connection, tenant, scope, "signer.signed", signedData(n));
      connection.commit();
      return event;
    }
  }

  /** Eventos do escopo lidos pelo administrador, que ignora a RLS. */
  private static List<AuditEvent> eventsAsAdmin(String scope) throws SQLException {
    try (Connection admin = db.admin()) {
      return AuditTrail.readScope(admin, scope);
    }
  }

  private static long[] headAsAdmin(String scope) throws SQLException {
    try (Connection admin = db.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT last_seq, (SELECT count(*) FROM audit_event e WHERE e.scope = c.scope)"
                    + " FROM audit_chain c WHERE scope = ?")) {
      statement.setString(1, scope);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return new long[] {result.getLong(1), result.getLong(2)};
      }
    }
  }

  private static String lastHashAsAdmin(String scope) throws SQLException {
    try (Connection admin = db.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT last_hash FROM audit_chain WHERE scope = ?")) {
      statement.setString(1, scope);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getString(1);
      }
    }
  }

  private static void assertContiguousChain(List<AuditEvent> events, long expectedSize) {
    assertThat(events).extracting(AuditEvent::seq).containsExactlyElementsOf(range(expectedSize));
    String previous = null;
    for (AuditEvent event : events) {
      assertThat(event.prevHash()).as("prev_hash of seq %d", event.seq()).isEqualTo(previous);
      assertThat(event.recomputeHash()).as("hash of seq %d", event.seq()).isEqualTo(event.hash());
      previous = event.hash();
    }
  }

  private static List<Long> range(long size) {
    return LongStream.rangeClosed(1, size).boxed().toList();
  }

  private static int count(Connection connection, String table) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT count(*) FROM " + table)) {
      result.next();
      return result.getInt(1);
    }
  }

  // RLS

  @Test
  void bothTablesForceTheTenantPolicyWithTheTransactionMark() throws SQLException {
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT c.relname, c.relrowsecurity, c.relforcerowsecurity,"
                    + " pg_get_userbyid(c.relowner),"
                    + " (SELECT count(*) FROM pg_policies p WHERE p.tablename = c.relname),"
                    + " (SELECT bool_and(p.policyname = 'tenant_isolation' AND p.permissive ="
                    + " 'PERMISSIVE' AND p.qual LIKE '%app.xact_id%' AND p.with_check LIKE"
                    + " '%app.xact_id%') FROM pg_policies p WHERE p.tablename = c.relname)"
                    + " FROM pg_class c WHERE c.relname IN ('audit_event', 'audit_chain')"
                    + " ORDER BY c.relname")) {
      int tables = 0;
      while (result.next()) {
        tables++;
        assertThat(result.getBoolean(2)).as("ENABLE on %s", result.getString(1)).isTrue();
        assertThat(result.getBoolean(3)).as("FORCE on %s", result.getString(1)).isTrue();
        assertThat(result.getString(4)).isEqualTo("app_migrator");
        assertThat(result.getInt(5)).isEqualTo(1);
        assertThat(result.getBoolean(6)).isTrue();
      }
      assertThat(tables).isEqualTo(2);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"audit_event", "audit_chain"})
  void transactionWithoutContextSeesNoRows(String table) throws SQLException {
    TenantRef tenant = newTenant();
    String scope = newEnvelopeScope();
    openScope(tenant, scope);
    appendCommitted(tenant, scope, 1);

    try (Connection connection = db.connectAs("app_api")) {
      connection.setAutoCommit(false);
      assertThat(count(connection, table)).isZero();
      connection.rollback();
    }
    // Controle: as linhas existem e o administrador, que ignora a RLS, as vê
    try (Connection admin = db.admin()) {
      assertThat(count(admin, table)).isPositive();
    }
  }

  @Test
  void contextOfAnotherAccountSeesNoRowsAndCannotAppend() throws SQLException {
    TenantRef owner = newTenant();
    TenantRef sibling = siblingOf(owner);
    String scope = newEnvelopeScope();
    openScope(owner, scope);
    appendCommitted(owner, scope, 1);

    try (Connection connection = db.apiTransaction(sibling)) {
      assertThat(AuditTrail.readScope(connection, scope)).isEmpty();
      assertThatThrownBy(
              () -> trail.append(connection, sibling, scope, "signer.signed", signedData(2)))
          .isInstanceOf(IllegalStateException.class);
      connection.rollback();
    }
    try (Connection connection = db.apiTransaction(owner)) {
      assertThat(AuditTrail.readScope(connection, scope)).hasSize(1);
      connection.rollback();
    }
  }

  @Test
  void contextCannotCreateTheHeadOfAnotherAccount() throws SQLException {
    TenantRef owner = newTenant();
    try (Connection connection = db.apiTransaction(owner)) {
      assertThatThrownBy(() -> trail.openScope(connection, siblingOf(owner), newEnvelopeScope()))
          .isInstanceOf(SQLException.class)
          .extracting(e -> ((SQLException) e).getSQLState())
          .isEqualTo("42501");
      connection.rollback();
    }
  }

  @Test
  void contextLeftInTheSessionDoesNotOpenTheNextTransaction() throws SQLException {
    TenantRef tenant = newTenant();
    String scope = newEnvelopeScope();
    openScope(tenant, scope);
    appendCommitted(tenant, scope, 1);

    try (Connection connection = db.apiTransaction(tenant)) {
      assertThat(AuditTrail.readScope(connection, scope)).hasSize(1);
      // Copia as cinco variáveis para a sessão, como faria um SET sem LOCAL por engano
      try (Statement statement = connection.createStatement()) {
        statement.execute(
            "SELECT set_config(name, current_setting(name), false) FROM unnest(ARRAY['app.scope',"
                + " 'app.env', 'app.org_id', 'app.account_id', 'app.xact_id']) AS name");
      }
      connection.commit();

      assertThat(AuditTrail.readScope(connection, scope)).isEmpty();
      assertThatThrownBy(
              () -> trail.append(connection, tenant, scope, "signer.signed", signedData(2)))
          .isInstanceOf(IllegalStateException.class);
      connection.rollback();
    }
  }

  // Concorrência

  private record Write(int backendPid, String transactionId, long seq) {}

  @Test
  void fiftyConcurrentAppendsInTheSameScopeProduceAContiguousChain() throws Exception {
    TenantRef tenant = newTenant();
    String scope = newEnvelopeScope();
    openScope(tenant, scope);
    int writers = 50;

    List<Connection> connections = new ArrayList<>();
    try {
      for (int i = 0; i < writers; i++) {
        Connection connection = db.connectAs("app_api");
        connection.setAutoCommit(false);
        connections.add(connection);
      }
      CountDownLatch ready = new CountDownLatch(writers);
      CountDownLatch go = new CountDownLatch(1);
      List<Future<Write>> futures = new ArrayList<>();
      try (ExecutorService pool = Executors.newFixedThreadPool(writers)) {
        for (int i = 0; i < writers; i++) {
          Connection connection = connections.get(i);
          long n = i;
          futures.add(
              pool.submit(() -> {
                ready.countDown();
                go.await();
                AuditTrail.openTenantContext(connection, tenant);
                int pid;
                String xid;
                try (Statement statement = connection.createStatement();
                    ResultSet result =
                        statement.executeQuery(
                            "SELECT pg_backend_pid(), pg_current_xact_id()::text")) {
                  result.next();
                  pid = result.getInt(1);
                  xid = result.getString(2);
                }
                AuditEvent event =
                    trail.append(connection, tenant, scope, "signer.signed", signedData(n));
                connection.commit();
                return new Write(pid, xid, event.seq());
              }));
        }
        ready.await();
        go.countDown();
      }
      List<Write> writes = new ArrayList<>();
      for (Future<Write> future : futures) {
        writes.add(future.get());
      }

      Set<Integer> pids = new HashSet<>();
      Set<String> transactions = new HashSet<>();
      writes.forEach(w -> pids.add(w.backendPid()));
      writes.forEach(w -> transactions.add(w.transactionId()));
      assertThat(pids).as("distinct connections").hasSize(writers);
      assertThat(transactions).as("distinct transactions").hasSize(writers);
      assertThat(writes).extracting(Write::seq).containsExactlyInAnyOrderElementsOf(range(writers));

      List<AuditEvent> events = eventsAsAdmin(scope);
      assertContiguousChain(events, writers);
      assertThat(headAsAdmin(scope)).containsExactly(writers, writers);
      assertThat(lastHashAsAdmin(scope)).isEqualTo(events.getLast().hash());
    } finally {
      for (Connection connection : connections) {
        connection.close();
      }
    }
  }

  @Test
  void rolledBackAppendLeavesNoGapNoEventAndNoHeadChange() throws SQLException {
    TenantRef tenant = newTenant();
    String scope = newEnvelopeScope();
    openScope(tenant, scope);
    for (long n = 1; n <= 3; n++) {
      appendCommitted(tenant, scope, n);
    }
    String headBefore = lastHashAsAdmin(scope);

    try (Connection connection = db.apiTransaction(tenant)) {
      AuditEvent lost = trail.append(connection, tenant, scope, "signer.signed", signedData(99));
      assertThat(lost.seq()).isEqualTo(4);
      // A transação de negócio falha depois do append
      connection.rollback();
    }

    assertThat(headAsAdmin(scope)).containsExactly(3, 3);
    assertThat(lastHashAsAdmin(scope)).isEqualTo(headBefore);

    AuditEvent next = appendCommitted(tenant, scope, 4);
    assertThat(next.seq()).isEqualTo(4);
    assertThat(next.prevHash()).isEqualTo(headBefore);
    assertContiguousChain(eventsAsAdmin(scope), 4);
  }

  @Test
  void appendsInDifferentScopesDoNotBlockEachOther() throws SQLException {
    TenantRef tenant = newTenant();
    String scopeA = newEnvelopeScope();
    String scopeB = newEnvelopeScope();
    openScope(tenant, scopeA);
    openScope(tenant, scopeB);

    try (Connection holder = db.apiTransaction(tenant)) {
      // A primeira transação acrescenta em A e segura a trava da cabeça de A
      trail.append(holder, tenant, scopeA, "signer.signed", signedData(1));
      int holderPid = backendPid(holder);

      try (Connection other = db.apiTransaction(tenant)) {
        setLockTimeout(other, "5s");
        AuditEvent inB = trail.append(other, tenant, scopeB, "signer.signed", signedData(1));
        other.commit();
        assertThat(inB.seq()).isEqualTo(1);
      }
      // A segunda concluiu enquanto a primeira continua aberta, segurando A
      assertThat(stateOf(holderPid)).isEqualTo("idle in transaction");

      // Controle: no mesmo escopo A, uma terceira transação espera a trava e desiste
      try (Connection blocked = db.apiTransaction(tenant)) {
        setLockTimeout(blocked, "200ms");
        assertThatThrownBy(
                () -> trail.append(blocked, tenant, scopeA, "signer.signed", signedData(2)))
            .isInstanceOf(SQLException.class)
            .extracting(e -> ((SQLException) e).getSQLState())
            .isEqualTo("55P03");
        blocked.rollback();
      }
      holder.commit();
    }

    assertThat(appendCommitted(tenant, scopeA, 2).seq()).isEqualTo(2);
    assertContiguousChain(eventsAsAdmin(scopeA), 2);
    assertContiguousChain(eventsAsAdmin(scopeB), 1);
  }

  private static int backendPid(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT pg_backend_pid()")) {
      result.next();
      return result.getInt(1);
    }
  }

  private static void setLockTimeout(Connection connection, String timeout) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT set_config('lock_timeout', ?, true)")) {
      statement.setString(1, timeout);
      statement.execute();
    }
  }

  private static String stateOf(int pid) throws SQLException {
    try (Connection admin = db.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT state FROM pg_stat_activity WHERE pid = ?")) {
      statement.setInt(1, pid);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getString(1);
      }
    }
  }

  // Relógio

  @Test
  void occurredAtComesFromTheInjectedClockTruncatedToMilliseconds() throws SQLException {
    SimulatedClock local = new SimulatedClock(Instant.parse("2026-12-11T13:15:30.123456789Z"));
    AuditTrail localTrail = new AuditTrail(local);
    TenantRef tenant = newTenant();
    String scope = newEnvelopeScope();
    openScope(tenant, scope);

    AuditEvent first;
    AuditEvent second;
    try (Connection connection = db.apiTransaction(tenant)) {
      first = localTrail.append(connection, tenant, scope, "signer.signed", signedData(1));
      local.advance(Duration.ofSeconds(90));
      second = localTrail.append(connection, tenant, scope, "signer.signed", signedData(2));
      connection.commit();
    }

    assertThat(first.occurredAt()).isEqualTo(Instant.parse("2026-12-11T13:15:30.123Z"));
    assertThat(second.occurredAt()).isEqualTo(Instant.parse("2026-12-11T13:17:00.123Z"));
    List<AuditEvent> stored = eventsAsAdmin(scope);
    assertThat(stored)
        .extracting(AuditEvent::occurredAt)
        .containsExactly(first.occurredAt(), second.occurredAt());
    assertThat(stored.getFirst().withoutHash())
        .containsEntry("occurred_at", "2026-12-11T13:15:30.123Z");
  }
}
