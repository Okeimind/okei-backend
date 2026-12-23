package io.github.okeimind.audit;

import static io.github.okeimind.audit.AuditFixtures.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditFixtures.StoredEvent;
import io.github.okeimind.audit.AuditFixtures.Tenant;
import io.github.okeimind.db.MigratedPostgres;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * {@code append} pela aplicação real conectada como {@code app_api}: 50 escritores concorrentes no
 * mesmo escopo, cada um com a própria conexão e a própria transação, rollback sem lacuna, escopos
 * que não se bloqueiam, o instante lido do relógio depois da trava e o retorno igual à linha
 * gravada. Mede também a latência, sem critério de aprovação.
 */
@Testcontainers
class AuditAppendConcurrencyIT {

  private static final int WRITERS = 50;
  private static final String TYPE = "signer.signed";

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;
  private static Tenant tenant;
  private static AuditActor actor;
  private static AuditApp app;

  @BeforeAll
  static void start() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    tenant = AuditFixtures.account(database, AuditFixtures.organization(database), PRODUCTION);
    actor = AuditActor.credential(UUID.randomUUID(), tenant.accountId());
    app =
        AuditApp.start(
            POSTGRES, database, "app_api", WRITERS + 4, AuditApp.FreePayloadApplication.class);
  }

  @AfterAll
  static void stop() {
    if (app != null) {
      app.close();
    }
  }

  private static AuditScope newEnvelope() {
    AuditScope scope = AuditScope.envelope(envelopeOf(tenant));
    app.startChain(tenant.account(), scope);
    return scope;
  }

  private static UUID envelopeOf(Tenant owner) {
    try {
      return AuditFixtures.envelope(database, owner);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static AppendedEvent append(AuditScope scope, Map<String, ?> data) {
    return app.append(tenant.account(), actor, scope, TYPE, data);
  }

  /** Uma transação de um escritor: conexão e transação conferidas, e o evento devolvido. */
  private record Written(int backendPid, String transactionId, AppendedEvent event) {}

  @Test
  void fiftyConcurrentAppendsInTheSameScopeProduceAContiguousChain() throws Exception {
    AuditScope scope = newEnvelope();
    CountDownLatch opened = new CountDownLatch(WRITERS);
    CountDownLatch go = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(WRITERS);
    List<Future<Written>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < WRITERS; i++) {
        int writer = i;
        futures.add(
            pool.submit(() ->
                app.tenants()
                    .call(
                        tenant.account(),
                        status -> {
                          Integer pid =
                              app.jdbc().queryForObject("SELECT pg_backend_pid()", Integer.class);
                          String xact =
                              app.jdbc()
                                  .queryForObject(
                                      "SELECT pg_current_xact_id()::text", String.class);
                          opened.countDown();
                          await(go);
                          AppendedEvent event =
                              ActorContext.call(
                                  actor,
                                  () ->
                                      app.trail()
                                          .append(scope, TYPE, Map.of("writer", (long) writer)));
                          return new Written(pid == null ? -1 : pid, xact, event);
                        })));
      }
      assertThat(opened.await(60, TimeUnit.SECONDS)).isTrue();
      go.countDown();
      List<Written> written = new ArrayList<>();
      for (Future<Written> future : futures) {
        written.add(future.get(120, TimeUnit.SECONDS));
      }

      assertThat(written.stream().map(Written::backendPid).distinct()).hasSize(WRITERS);
      assertThat(written.stream().map(Written::transactionId).distinct()).hasSize(WRITERS);
      assertThat(written.stream().map(w -> w.event().seq()).sorted())
          .containsExactlyElementsOf(LongStream.rangeClosed(1, WRITERS).boxed().toList());
    } finally {
      pool.shutdownNow();
    }

    try (Connection admin = database.admin()) {
      List<StoredEvent> events = AuditFixtures.events(admin, PRODUCTION, scope);
      assertChain(events, WRITERS);
      assertThat(AuditFixtures.head(admin, PRODUCTION, scope))
          .containsExactly(String.valueOf(WRITERS), events.getLast().hash());
    }
  }

  /**
   * Com {@code SET CONSTRAINTS ALL IMMEDIATE} na transação de quem chama, o append continua
   * passando: ele adia a conferência do {@code COMMIT} antes de gravar o evento.
   */
  @Test
  void appendWorksWhenTheCallerMadeTheConstraintsImmediate() throws SQLException {
    AuditScope scope = newEnvelope();

    AppendedEvent event =
        app.tenants()
            .call(
                tenant.account(),
                status -> {
                  app.jdbc().execute("SET CONSTRAINTS ALL IMMEDIATE");
                  return ActorContext.call(
                      actor, () -> app.trail().append(scope, TYPE, Map.of("step", 1L)));
                });

    assertThat(event.seq()).isEqualTo(1);
    try (Connection admin = database.admin()) {
      assertChain(AuditFixtures.events(admin, PRODUCTION, scope), 1);
    }
  }

  @Test
  void returnedEventIsTheRowReadBack() throws SQLException {
    AuditScope scope = newEnvelope();

    AppendedEvent first = append(scope, Map.of("step", 1L));
    AppendedEvent second = append(scope, Map.of("step", 2L));

    try (Connection admin = database.admin()) {
      List<StoredEvent> events = AuditFixtures.events(admin, PRODUCTION, scope);
      assertThat(List.of(first, second))
          .containsExactlyElementsOf(
              events.stream()
                  .map(e ->
                      new AppendedEvent(e.environment(), e.scope(), e.seq(), e.hash(), e.type()))
                  .toList());
      assertChain(events, 2);
    }
  }

  @Test
  void rolledBackAppendLeavesNoGapAndNoHeadChange() throws SQLException {
    AuditScope scope = newEnvelope();
    for (int i = 0; i < 3; i++) {
      append(scope, Map.of("step", (long) i));
    }

    AppendedEvent undone =
        app.tenants()
            .call(
                tenant.account(),
                status -> {
                  AppendedEvent event =
                      ActorContext.call(
                          actor, () -> app.trail().append(scope, TYPE, Map.of("step", 3L)));
                  status.setRollbackOnly();
                  return event;
                });
    assertThat(undone.seq()).isEqualTo(4);

    try (Connection admin = database.admin()) {
      List<StoredEvent> events = AuditFixtures.events(admin, PRODUCTION, scope);
      assertThat(events).hasSize(3);
      assertThat(AuditFixtures.head(admin, PRODUCTION, scope))
          .containsExactly("3", events.getLast().hash());
    }

    AppendedEvent next = append(scope, Map.of("step", 4L));
    assertThat(next.seq()).isEqualTo(4);
    try (Connection admin = database.admin()) {
      assertChain(AuditFixtures.events(admin, PRODUCTION, scope), 4);
    }
  }

  @Test
  void lockedScopeDoesNotBlockAnotherScope() throws Exception {
    AuditScope locked = newEnvelope();
    AuditScope free = newEnvelope();
    CountDownLatch holding = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> holder =
          pool.submit(() ->
              app.tenants()
                  .call(
                      tenant.account(),
                      status -> {
                        ActorContext.run(actor, () -> app.trail().append(locked, TYPE, Map.of()));
                        Integer pid =
                            app.jdbc().queryForObject("SELECT pg_backend_pid()", Integer.class);
                        holding.countDown();
                        await(release);
                        return pid;
                      }));
      assertThat(holding.await(30, TimeUnit.SECONDS)).isTrue();

      AppendedEvent other =
          app.tenants()
              .call(
                  tenant.account(),
                  status -> {
                    app.jdbc().execute("SET LOCAL lock_timeout = '5s'");
                    return ActorContext.call(actor, () -> app.trail().append(free, TYPE, Map.of()));
                  });
      assertThat(other.seq()).isEqualTo(1);

      // Controle: o escopo travado de fato espera, e a terceira transação desiste.
      assertThatThrownBy(() ->
              app.tenants()
                  .run(
                      tenant.account(),
                      status -> {
                        app.jdbc().execute("SET LOCAL lock_timeout = '200ms'");
                        ActorContext.run(actor, () -> app.trail().append(locked, TYPE, Map.of()));
                      }))
          .isInstanceOfSatisfying(
              AuditRejectedException.class,
              e -> {
                assertThat(e.reason()).isEqualTo(AuditRejectedException.Reason.WRITE_FAILED);
                assertThat(e.sqlState()).isEqualTo("55P03");
              });

      release.countDown();
      holder.get(30, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
    assertThat(append(locked, Map.of()).seq()).isEqualTo(2);
  }

  /**
   * O instante vem do relógio lido depois da trava: o escritor que espera a trava grava o instante
   * de quando a recebeu, depois de o relógio andar 90 segundos.
   */
  @Test
  void occurredAtIsReadFromTheClockAfterTheLock() throws Exception {
    AuditScope scope = newEnvelope();
    Instant before = Instant.parse("2026-12-12T11:00:00Z");
    app.clock().set(before);
    CountDownLatch holding = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> holder =
          pool.submit(() ->
              app.tenants()
                  .run(
                      tenant.account(),
                      status -> {
                        ActorContext.run(actor, () -> app.trail().append(scope, TYPE, Map.of()));
                        holding.countDown();
                        await(release);
                      }));
      assertThat(holding.await(30, TimeUnit.SECONDS)).isTrue();
      Future<AppendedEvent> waiter = pool.submit(() -> append(scope, Map.of()));
      waitUntilBlocked();
      app.clock().advance(Duration.ofSeconds(90));
      release.countDown();
      holder.get(30, TimeUnit.SECONDS);
      assertThat(waiter.get(30, TimeUnit.SECONDS).seq()).isEqualTo(2);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
    try (Connection admin = database.admin()) {
      List<StoredEvent> events = AuditFixtures.events(admin, PRODUCTION, scope);
      assertThat(events.get(0).occurredAt()).isEqualTo(before);
      assertThat(events.get(1).occurredAt()).isEqualTo(before.plusSeconds(90));
    }
  }

  @Test
  void occurredAtIsTruncatedToMillisecondsAndRecalculates() throws SQLException {
    AuditScope scope = newEnvelope();
    List<Instant> instants =
        List.of(
            Instant.parse("2026-12-12T12:00:00Z"),
            Instant.parse("2026-12-12T12:00:00.500Z"),
            Instant.parse("2026-12-12T12:00:00.123456Z"));
    for (Instant instant : instants) {
      app.clock().set(instant);
      append(scope, Map.of());
    }

    try (Connection admin = database.admin()) {
      List<StoredEvent> events = AuditFixtures.events(admin, PRODUCTION, scope);
      assertThat(events.stream().map(StoredEvent::occurredAt))
          .containsExactlyElementsOf(
              instants.stream().map(i -> i.truncatedTo(ChronoUnit.MILLIS)).toList());
      assertChain(events, 3);
    }
  }

  /** Os números do payload lidos de volta do {@code jsonb} dão o mesmo hash do append. */
  @Test
  void payloadNumbersReadBackFromJsonbGiveTheSameHash() throws SQLException {
    AuditScope scope = newEnvelope();
    Map<String, @Nullable Object> data = new LinkedHashMap<>();
    data.put("integer", 42L);
    data.put("one", 1.0);
    data.put("big", 1.0E21);
    data.put("tiny", 5e-324);
    AppendedEvent event = append(scope, data);

    try (Connection admin = database.admin()) {
      StoredEvent stored = AuditFixtures.events(admin, PRODUCTION, scope).getFirst();
      assertThat(stored.payload())
          .isEqualTo(
              "{\"big\": 1000000000000000000000, \"one\": 1, \"tiny\": 0."
                  + "0".repeat(323)
                  + "5, \"integer\": 42}");
      assertThat(stored.recomputedHash()).isEqualTo(event.hash()).isEqualTo(stored.hash());
    }
  }

  /**
   * Latência do append, sem critério: mediana e p95 de 50 escritores no mesmo escopo e em escopos
   * diferentes, cada amostra uma transação inteira. A primeira rodada aquece e fica fora.
   */
  @Test
  void measuresAppendLatency() throws Exception {
    List<Double> sameScope = rounds(true);
    List<Double> ownScope = rounds(false);
    String report =
        String.format(
            Locale.ROOT,
            "append latency ms (median / p95), %d writers%n"
                + "same scope: %.2f / %.2f (%d samples)%n"
                + "one scope per append: %.2f / %.2f (%d samples)%n",
            WRITERS,
            percentile(sameScope, 50),
            percentile(sameScope, 95),
            sameScope.size(),
            percentile(ownScope, 50),
            percentile(ownScope, 95),
            ownScope.size());
    Path output = Path.of("target", "audit-latency.txt");
    Files.createDirectories(output.getParent());
    Files.writeString(output, report, StandardCharsets.UTF_8);
    System.out.print(report);
    assertThat(sameScope).hasSize(WRITERS * 4);
  }

  private static List<Double> rounds(boolean sameScope) throws Exception {
    List<Double> samples = Collections.synchronizedList(new ArrayList<>());
    ExecutorService pool = Executors.newFixedThreadPool(WRITERS);
    try {
      for (int round = 0; round < 5; round++) {
        AuditScope shared = newEnvelope();
        List<AuditScope> scopes = new ArrayList<>();
        for (int i = 0; i < WRITERS; i++) {
          scopes.add(sameScope ? shared : newEnvelope());
        }
        boolean warmUp = round == 0;
        CyclicBarrier barrier = new CyclicBarrier(WRITERS);
        List<Future<?>> futures = new ArrayList<>();
        for (AuditScope scope : scopes) {
          futures.add(
              pool.submit(() -> {
                barrier.await(30, TimeUnit.SECONDS);
                long start = System.nanoTime();
                append(scope, Map.of());
                if (!warmUp) {
                  samples.add((System.nanoTime() - start) / 1_000_000.0);
                }
                return null;
              }));
        }
        for (Future<?> future : futures) {
          future.get(120, TimeUnit.SECONDS);
        }
      }
    } finally {
      pool.shutdownNow();
    }
    return samples;
  }

  private static double percentile(List<Double> samples, int percent) {
    List<Double> sorted = new ArrayList<>(samples);
    Collections.sort(sorted);
    int rank = (int) Math.ceil(percent / 100.0 * sorted.size());
    return sorted.get(Math.max(0, rank - 1));
  }

  /** seq de 1 a n, cada prev_hash igual ao hash anterior e cada hash recalculado igual. */
  static void assertChain(List<StoredEvent> events, int size) {
    assertThat(events.stream().map(StoredEvent::seq))
        .containsExactlyElementsOf(LongStream.rangeClosed(1, size).boxed().toList());
    Set<String> hashes = new HashSet<>();
    String previous = null;
    for (StoredEvent event : events) {
      assertThat(event.prevHash()).isEqualTo(previous);
      assertThat(event.recomputedHash()).isEqualTo(event.hash());
      hashes.add(event.hash());
      previous = event.hash();
    }
    assertThat(hashes).hasSize(size);
  }

  private static void waitUntilBlocked() throws SQLException, InterruptedException {
    try (Connection admin = database.admin()) {
      for (int i = 0; i < 300; i++) {
        if (AuditFixtures.count(
                admin,
                "SELECT count(*) FROM pg_stat_activity WHERE usename = 'app_api'"
                    + " AND wait_event_type = 'Lock'")
            > 0) {
          return;
        }
        Thread.sleep(20);
      }
    }
    throw new AssertionError("the second writer never waited for the lock");
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(60, TimeUnit.SECONDS)) {
        throw new IllegalStateException("latch timed out");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
