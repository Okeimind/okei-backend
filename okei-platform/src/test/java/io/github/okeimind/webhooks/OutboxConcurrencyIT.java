package io.github.okeimind.webhooks;

import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_CREATED;
import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_SENT;
import static io.github.okeimind.audit.AuditEventTypes.SIGNER_REMINDED;
import static io.github.okeimind.audit.AuditEventTypes.SIGNER_SIGNED;
import static io.github.okeimind.webhooks.OutboxFixtures.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.webhooks.OutboxFixtures.Tenant;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Concorrência do outbox pela aplicação real com o papel da API: 32 threads, cada uma com a própria
 * conexão, gravam eventos de webhook e eventos sem a marca em 8 envelopes quentes e em envelopes
 * frios, com um terço das transações desfeitas por exceção, até o volume fixo de transações
 * confirmadas de {@link OutboxStressVolume}, em três rodadas. As contagens esperadas saem do plano,
 * sorteado antes da corrida, e a conferência entre trilha e outbox roda no fim de cada rodada.
 * Também: a escrita no outbox não segura trava além da transação nem espera outra, e nenhuma trava
 * consultiva fica retida.
 */
@Testcontainers
class OutboxConcurrencyIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final int THREADS = 32;
  private static final int HOT_ENVELOPES = 8;
  private static final int COLD_ENVELOPES = 256;
  private static final int ROUNDS = 3;

  private static final List<String> ELIGIBLE = List.of(ENVELOPE_CREATED, SIGNER_SIGNED);
  private static final List<String> NOT_ELIGIBLE = List.of(ENVELOPE_SENT, SIGNER_REMINDED);

  private static MigratedPostgres database;
  private static OutboxApp app;
  private static Tenant tenant;

  @BeforeAll
  static void start() throws Exception {
    database = MigratedPostgres.migrate(POSTGRES);
    app = OutboxApp.start(database, "app_api", THREADS + 2);
    tenant = OutboxFixtures.account(database, OutboxFixtures.organization(database), PRODUCTION);
  }

  @AfterAll
  static void stop() {
    if (app != null) {
      app.close();
    }
  }

  /** Uma transação planejada: o envelope, o tipo e se ela é desfeita. */
  record Planned(int envelope, String type, boolean rollback) {}

  /** Falha injetada que desfaz a transação. */
  static final class Injected extends RuntimeException {
    private static final long serialVersionUID = 1L;

    Injected() {
      super("injected rollback", null, false, false);
    }
  }

  /** Resultado de uma rodada, para o registro. */
  record Round(
      int round,
      int planned,
      long committed,
      long rolledBack,
      long unexpected,
      long duplicates,
      long trail,
      long outbox,
      Duration elapsed) {}

  @Test
  @Timeout(value = 60, unit = TimeUnit.MINUTES)
  void threeRoundsOfFixedVolumeKeepTrailAndOutboxInStep() throws Exception {
    int committedPerRound =
        OutboxStressVolume.committedPerRound(
            System.getProperty(OutboxStressVolume.PROPERTY), System.getenv());
    List<Round> rounds = new ArrayList<>();
    for (int round = 1; round <= ROUNDS; round++) {
      rounds.add(round(round, committedPerRound));
    }
    for (Round round : rounds) {
      System.out.println("outbox stress " + round);
    }
  }

  private static Round round(int round, int committedPerRound) throws Exception {
    List<UUID> envelopes = new ArrayList<>();
    for (int i = 0; i < HOT_ENVELOPES + COLD_ENVELOPES; i++) {
      UUID envelope = OutboxFixtures.envelope(database, tenant);
      app.startChain(tenant.account(), AuditScope.envelope(envelope));
      envelopes.add(envelope);
    }

    // O plano e a resposta certa, antes da corrida.
    SplittableRandom random = new SplittableRandom(0x6_3L * round);
    List<Planned> plan = new ArrayList<>();
    Map<Integer, long[]> expected = new HashMap<>();
    int committed = 0;
    while (committed < committedPerRound) {
      int envelope =
          random.nextBoolean()
              ? random.nextInt(HOT_ENVELOPES)
              : HOT_ENVELOPES + random.nextInt(COLD_ENVELOPES);
      boolean eligible = random.nextBoolean();
      String type = (eligible ? ELIGIBLE : NOT_ELIGIBLE).get(random.nextInt(2));
      boolean rollback = random.nextInt(3) == 0;
      plan.add(new Planned(envelope, type, rollback));
      if (!rollback) {
        committed++;
        long[] counts = expected.computeIfAbsent(envelope, key -> new long[2]);
        counts[0]++;
        if (eligible) {
          counts[1]++;
        }
      }
    }

    AtomicInteger next = new AtomicInteger();
    AtomicLong confirmed = new AtomicLong();
    AtomicLong rolledBack = new AtomicLong();
    AtomicLong unexpected = new AtomicLong();
    AtomicLong duplicates = new AtomicLong();
    Map<Integer, long[]> seen = new ConcurrentHashMap<>();
    AuditActor actor = tenant.actor();
    UUID signer = UUID.randomUUID();
    long started = System.nanoTime();
    List<String> lines = new ArrayList<>();
    try (CapturedLogs captured = CapturedLogs.start()) {
      ExecutorService pool = Executors.newFixedThreadPool(THREADS);
      try {
        List<Future<?>> workers = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
          workers.add(
              pool.submit(() -> {
                for (int i = next.getAndIncrement();
                    i < plan.size() && unexpected.get() == 0;
                    i = next.getAndIncrement()) {
                  Planned planned = plan.get(i);
                  try {
                    run(envelopes.get(planned.envelope()), planned, actor, signer);
                    confirmed.incrementAndGet();
                    long[] counts = seen.computeIfAbsent(planned.envelope(), key -> new long[2]);
                    synchronized (counts) {
                      counts[0]++;
                      if (ELIGIBLE.contains(planned.type())) {
                        counts[1]++;
                      }
                    }
                  } catch (Injected e) {
                    rolledBack.incrementAndGet();
                  } catch (OutboxRejectedException e) {
                    unexpected.incrementAndGet();
                    if ("23505".equals(e.sqlState())) {
                      duplicates.incrementAndGet();
                    }
                  } catch (RuntimeException e) {
                    unexpected.incrementAndGet();
                  }
                }
              }));
        }
        for (Future<?> worker : workers) {
          worker.get(50, TimeUnit.MINUTES);
        }
      } finally {
        pool.shutdownNow();
        assertThat(pool.awaitTermination(1, TimeUnit.MINUTES)).isTrue();
      }
      lines.addAll(captured.lines());
    }
    Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

    assertThat(unexpected.get()).as("falhas fora do plano").isZero();
    assertThat(duplicates.get()).as("chave duplicada vista pela aplicação").isZero();
    assertThat(confirmed.get()).isEqualTo(committedPerRound);
    for (Map.Entry<Integer, long[]> entry : expected.entrySet()) {
      assertThat(seen.get(entry.getKey()))
          .as("cliente " + entry.getKey())
          .containsExactly(entry.getValue());
    }
    assertThat(String.join("", lines)).doesNotContain("Failing row contains");

    long trail;
    long outbox;
    try (Connection admin = database.admin()) {
      assertThat(OutboxConference.check(admin, envelopes, ELIGIBLE)).isEmpty();
      for (int i = 0; i < envelopes.size(); i++) {
        long[] want = expected.getOrDefault(i, new long[2]);
        assertThat(OutboxConference.counts(admin, envelopes.get(i)))
            .as("envelope " + i)
            .containsExactly(want[0], want[1]);
      }
      trail = OutboxConference.total(admin, "audit_event", envelopes);
      outbox = OutboxConference.total(admin, "outbox_event", envelopes);
      assertThat(
              OutboxFixtures.count(
                  admin, "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory'"))
          .isZero();
    }
    long expectedOutbox = expected.values().stream().mapToLong(counts -> counts[1]).sum();
    assertThat(outbox).isEqualTo(expectedOutbox);
    assertThat(trail).isEqualTo(committedPerRound);
    return new Round(
        round,
        plan.size(),
        confirmed.get(),
        rolledBack.get(),
        unexpected.get(),
        duplicates.get(),
        trail,
        outbox,
        elapsed);
  }

  private static void run(UUID envelope, Planned planned, AuditActor actor, UUID signer) {
    app.tenants()
        .run(
            tenant.account(),
            status ->
                ActorContext.run(
                    actor,
                    () -> {
                      AppendedEvent appended =
                          app.trail()
                              .append(
                                  AuditScope.envelope(envelope),
                                  planned.type(),
                                  OutboxFixtures.trailData(planned.type(), signer));
                      if (ELIGIBLE.contains(planned.type())) {
                        app.outbox()
                            .outbox(appended, OutboxFixtures.payload(planned.type(), signer));
                      }
                      if (planned.rollback()) {
                        throw new Injected();
                      }
                    }));
  }

  // Travas

  @Test
  @Timeout(value = 2, unit = TimeUnit.MINUTES)
  void outboxWriteHoldsNoLockOfItsOwnAndWaitsOnlyForTheTrailOfTheSameEnvelope() throws Exception {
    UUID busy = OutboxFixtures.envelope(database, tenant);
    UUID free = OutboxFixtures.envelope(database, tenant);
    for (UUID envelope : List.of(busy, free)) {
      app.startChain(tenant.account(), AuditScope.envelope(envelope));
    }
    AuditActor actor = tenant.actor();
    CountDownLatch holding = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger holderPid = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> holder =
          pool.submit(() ->
              app.tenants()
                  .run(
                      tenant.account(),
                      status ->
                          ActorContext.run(
                              actor,
                              () -> {
                                writeEvent(busy);
                                holderPid.set(pid());
                                holding.countDown();
                                await(release);
                              })));
      assertThat(holding.await(30, TimeUnit.SECONDS)).isTrue();

      // Outro envelope: conclui sem espera, com lock_timeout curto como controle.
      app.tenants()
          .run(
              tenant.account(),
              status ->
                  ActorContext.run(
                      actor,
                      () -> {
                        app.jdbc().execute("SET LOCAL lock_timeout = '200ms'");
                        writeEvent(free);
                      }));

      // Mesmo envelope: espera a trava da cabeça da trilha, só ela.
      AtomicInteger waiterPid = new AtomicInteger();
      Future<?> waiter =
          pool.submit(() ->
              app.tenants()
                  .run(
                      tenant.account(),
                      status ->
                          ActorContext.run(
                              actor,
                              () -> {
                                waiterPid.set(pid());
                                writeEvent(busy);
                              })));
      List<String> waiting = waitingLocks(waiterPid, holderPid.get());
      assertThat(waiting).isNotEmpty();
      assertThat(waiting).allMatch(lock -> !lock.contains("outbox_event"));
      assertThat(waiting)
          .anyMatch(lock -> lock.startsWith("transactionid") || lock.contains("audit_chain"));

      release.countDown();
      holder.get(30, TimeUnit.SECONDS);
      waiter.get(30, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      pool.shutdownNow();
      assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }

    try (Connection admin = database.admin()) {
      assertThat(OutboxConference.counts(admin, busy)).containsExactly(2L, 2L);
      assertThat(OutboxConference.counts(admin, free)).containsExactly(1L, 1L);
      assertThat(
              OutboxFixtures.count(
                  admin, "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory'"))
          .isZero();
    }
  }

  private static void writeEvent(UUID envelope) {
    AppendedEvent appended =
        app.trail().append(AuditScope.envelope(envelope), ENVELOPE_CREATED, Map.of());
    app.outbox().outbox(appended, OutboxFixtures.envelopePayload().status("in_progress"));
  }

  private static int pid() {
    return app.jdbc().queryForObject("SELECT pg_backend_pid()", Integer.class);
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(60, TimeUnit.SECONDS)) {
        throw new IllegalStateException("not released");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /**
   * Travas que a transação que espera ainda não obteve, como {@code tipo relação}, quando ela está
   * bloqueada pela que segura a cabeça. Espera com teto de tentativas, sem sono.
   */
  private static List<String> waitingLocks(AtomicInteger waiterPid, int holder)
      throws SQLException {
    try (Connection admin = database.admin()) {
      for (int attempt = 0; attempt < 200_000; attempt++) {
        int pid = waiterPid.get();
        if (pid != 0
            && OutboxFixtures.rows(admin, "SELECT pg_blocking_pids(?)::text", pid)
                .getFirst()
                .equals("{" + holder + "}")) {
          return OutboxFixtures.rows(
              admin,
              "SELECT l.locktype || ' ' || coalesce(c.relname, '-') FROM pg_locks l"
                  + " LEFT JOIN pg_class c ON c.oid = l.relation"
                  + " WHERE l.pid = ? AND NOT l.granted",
              pid);
        }
        Thread.onSpinWait();
      }
    }
    throw new AssertionError("the second transaction did not wait for the first");
  }
}
