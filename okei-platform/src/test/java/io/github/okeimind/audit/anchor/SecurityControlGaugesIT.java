package io.github.okeimind.audit.anchor;

import static io.github.okeimind.audit.anchor.AnchorRig.PRODUCTION;
import static io.github.okeimind.audit.anchor.AnchorRig.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.ControlRunFixture;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.privacy.KeystorePartitions;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.privacy.Tombstone;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyTombstoneRepository;
import io.github.okeimind.privacy.internal.keys.KeyMaintenanceSchedules;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite;
import io.github.okeimind.privacy.internal.keys.KeystoreWalCycle;
import io.github.okeimind.shared.ControlRuns;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O instante da última execução concluída dos cinco controles periódicos: o checkpoint e a
 * conferência diária, por ambiente, a reescrita do keystore, o ciclo de WAL e o verificador de
 * destruição. Cada um avança só na conclusão; a execução que falha, para, é interrompida ou não tem
 * nada a fazer deixa o valor onde estava. Antes da primeira conclusão conhecida a série não existe,
 * e nunca vale zero.
 *
 * <p>Os nomes ficam fixos aqui. O relógio é simulado, em segundo inteiro, em {@code .500} e em
 * microssegundos, e o valor é o segundo inteiro do instante.
 */
@Testcontainers
class SecurityControlGaugesIT {

  private static final String CHECKPOINT = "okei.anchor.checkpoint.last.success";
  private static final String CONFERENCE = "okei.anchor.conference.last.success";
  private static final String REWRITE = "okei.keystore.rewrite.round.last.success";
  private static final String REWRITE_BY_PARTITION = "okei.keystore.rewrite.last.success";
  private static final String WAL_CYCLE = "okei.keystore.wal.cycle.last.success";
  private static final String VERIFIER = "okei.privacy.destruction.verifier.last.success";

  /** Endereço sem nada escutando. */
  private static final String DEAD = "jdbc:postgresql://127.0.0.1:9/unused";

  private static final String SLOT = "okei_gauges_probe";

  private static final String ANCHOR_CONFERENCE = "anchor_conference";
  private static final String DESTRUCTION_VERIFIER = "destruction_verifier";

  @Container
  private static final PostgreSQLContainer MAIN =
      io.github.okeimind.db.MigratedPostgres.newContainer();

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  private static AnchorRig rig;
  private static KeystorePostgres keystore;
  private static DataSource maintainer;
  private static MutableClock clock;
  private static ControlRunFixture runs;

  private SwitchableWorm worm;

  @BeforeAll
  static void start() throws SQLException {
    rig = AnchorRig.start(MAIN);
    clock = rig.db.clock;
    runs = new ControlRunFixture(rig.db.database);
    keystore = KeystorePostgres.migrate(KEYSTORE);
    maintainer = keystore("ks_maintainer");
  }

  @AfterAll
  static void stop() {
    if (rig != null) {
      rig.close();
    }
  }

  @BeforeEach
  void freshState() throws SQLException {
    rig.reset();
    worm = new SwitchableWorm(rig.worm);
    rig.worm = worm;
    keystore.executeAsAdmin("SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots");
    keystore.executeAsAdmin(
        "UPDATE public.signer_key_rewrite SET last_success_at = NULL, last_attempt_at = NULL,"
            + " consecutive_failures = 0, last_error_code = NULL");
    keystore.setWalCycle("NULL", "NULL");
  }

  /**
   * Relógio da aplicação uma hora à frente do banco, com a fração de segundo dada. O ciclo de WAL
   * segue o banco: o que ele publicar com a hora da aplicação fica uma hora adiantado e aparece.
   */
  private static void clockAheadOfTheDatabase(long micros) {
    clock.set(
        Instant.now()
            .truncatedTo(ChronoUnit.SECONDS)
            .plus(Duration.ofHours(1))
            .plus(micros, ChronoUnit.MICROS));
  }

  /** O instante da última conclusão do controle, gravado pelo banco, em segundos inteiros. */
  private static double recorded(String control, String environment) throws SQLException {
    return seconds(runs.row(control, environment).orElseThrow().concludedAt());
  }

  /** O {@code succeeded_at} do ciclo de WAL, gravado pelo banco, em segundos inteiros. */
  private static double walCycleCompleted() throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT floor(EXTRACT(EPOCH FROM succeeded_at)) FROM public.maintenance_run"
                    + " WHERE task = 'wal_cycle' AND succeeded_at IS NOT NULL")) {
      assertThat(result.next()).as("ciclo concluído").isTrue();
      return result.getDouble(1);
    }
  }

  private static PGSimpleDataSource keystore(String role) throws SQLException {
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(keystore.jdbcUrl());
    dataSource.setUser(role);
    dataSource.setPassword(keystore.passwordOf(role));
    return dataSource;
  }

  /** Banco que recusa a conexão. */
  private static DataSource unreachable() {
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(DEAD);
    dataSource.setUser("unused");
    dataSource.setPassword("unused");
    return dataSource;
  }

  /** Valor da série, ou nulo quando ela não existe. */
  private static @Nullable Double value(MeterRegistry registry, String name, String... tags) {
    Gauge gauge = registry.find(name).tags(tags).gauge();
    return gauge == null ? null : gauge.value();
  }

  private static @Nullable Double checkpoint(MeterRegistry registry, String environment) {
    return value(registry, CHECKPOINT, "environment", environment);
  }

  private static @Nullable Double conference(MeterRegistry registry, String environment) {
    return value(registry, CONFERENCE, "environment", environment);
  }

  private static double seconds(Instant instant) {
    return instant.getEpochSecond();
  }

  // Checkpoint

  /**
   * O valor é o instante em que o checkpoint ficou gravado, sete segundos depois do começo da
   * rodada. A rodada sem nada a gravar não o avança, e o batimento vazio avança.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {"2026-12-19T10:00:00Z", "2026-12-19T10:00:00.500Z", "2026-12-19T10:00:00.123456Z"})
  void theCheckpointGaugeAdvancesOnlyWithTheRoundThatWrites(String start) throws SQLException {
    clock.set(Instant.parse(start));
    rig.envelopeWithEvents(PRODUCTION, 2);
    Checkpointer slow =
        rig.checkpointer(
            new Checkpointer.Hooks(() -> {}, () -> clock.advance(Duration.ofSeconds(7))));
    assertThat(checkpoint(rig.registry, PRODUCTION)).as("antes da primeira").isNull();

    assertThat(slow.run(PRODUCTION).outcome()).isEqualTo(Checkpointer.Outcome.WRITTEN);
    double written = seconds(Instant.parse(start).plusSeconds(7));
    assertThat(checkpoint(rig.registry, PRODUCTION)).isEqualTo(written);

    for (int minute = 0; minute < 5; minute++) {
      clock.advance(Duration.ofMinutes(1));
      assertThat(slow.run(PRODUCTION).outcome()).isEqualTo(Checkpointer.Outcome.IDLE);
      assertThat(checkpoint(rig.registry, PRODUCTION)).as("rodada sem gravar").isEqualTo(written);
    }

    clock.advance(Duration.ofHours(1));
    Checkpointer.Round heartbeat = slow.run(PRODUCTION);
    assertThat(heartbeat.outcome()).isEqualTo(Checkpointer.Outcome.WRITTEN);
    assertThat(heartbeat.written().leaves()).isEmpty();
    assertThat(checkpoint(rig.registry, PRODUCTION)).isEqualTo(seconds(clock.instant()));
  }

  /** O que impede a rodada de concluir. */
  private enum Failure {
    WORM_READ,
    WORM_WRITE,
    TSA_DOWN,
    TSA_REFUSED,
    KEY_TAKEN,
    HALTED,
    DATABASE_DOWN,
    CRASH
  }

  @ParameterizedTest
  @EnumSource(Failure.class)
  void aRoundThatDoesNotConcludeLeavesTheCheckpointGaugeWhereItWas(Failure failure)
      throws SQLException {
    rig.envelopeWithEvents(PRODUCTION, 2);
    assertThat(rig.checkpointer().run(PRODUCTION).outcome())
        .isEqualTo(Checkpointer.Outcome.WRITTEN);
    double before = seconds(clock.instant());
    rig.envelopeWithEvents(PRODUCTION, 1);
    clock.advance(Duration.ofMinutes(30));

    Checkpointer.Outcome outcome =
        switch (failure) {
          case WORM_READ -> {
            worm.failReads = true;
            yield rig.checkpointer().run(PRODUCTION).outcome();
          }
          case WORM_WRITE -> {
            worm.failWrites = true;
            yield rig.checkpointer().run(PRODUCTION).outcome();
          }
          case TSA_DOWN -> {
            rig.productionTsa.mode(AnchorTsa.Mode.UNAVAILABLE);
            yield rig.checkpointer().run(PRODUCTION).outcome();
          }
          case TSA_REFUSED -> {
            rig.productionTsa.mode(AnchorTsa.Mode.REJECTED);
            yield rig.checkpointer().run(PRODUCTION).outcome();
          }
          case KEY_TAKEN -> {
            Checkpointer other = otherInstance();
            yield rig.checkpointer(new Checkpointer.Hooks(() -> other.run(PRODUCTION), () -> {}))
                .run(PRODUCTION)
                .outcome();
          }
          case HALTED -> {
            rig.worm = rig.newLocalWorm();
            assertThat(rig.checkpointer().run(PRODUCTION).outcome())
                .isEqualTo(Checkpointer.Outcome.HALTED);
            clock.advance(Duration.ofHours(1));
            yield rig.checkpointer().run(PRODUCTION).outcome();
          }
          case DATABASE_DOWN -> {
            Checkpointer down = rig.checkpointer(unreachable(), Checkpointer.Hooks.NONE);
            assertThatThrownBy(() -> down.run(PRODUCTION)).isInstanceOf(RuntimeException.class);
            yield null;
          }
          case CRASH -> {
            Checkpointer crashing =
                rig.checkpointer(
                    new Checkpointer.Hooks(
                        () -> {},
                        () -> {
                          throw new IllegalStateException("crash before the database");
                        }));
            assertThatThrownBy(() -> crashing.run(PRODUCTION))
                .hasMessage("crash before the database");
            yield null;
          }
        };

    assertThat(outcome)
        .isEqualTo(
            switch (failure) {
              case WORM_READ, WORM_WRITE -> Checkpointer.Outcome.WORM_UNAVAILABLE;
              case TSA_DOWN -> Checkpointer.Outcome.STAMP_UNAVAILABLE;
              case TSA_REFUSED -> Checkpointer.Outcome.STAMP_REFUSED;
              case KEY_TAKEN -> Checkpointer.Outcome.KEY_TAKEN;
              case HALTED -> Checkpointer.Outcome.HALTED;
              case DATABASE_DOWN, CRASH -> null;
            });
    assertThat(checkpoint(rig.registry, PRODUCTION)).isEqualTo(before);
  }

  /** Outra instância do {@code worker}: mesmo banco e mesma WORM, métricas próprias. */
  private Checkpointer otherInstance() {
    return new Checkpointer(
        new JdbcAnchorStore(rig.worker),
        rig.worm,
        rig.timestamps,
        clock,
        new AnchorMetrics(new SimpleMeterRegistry(), clock),
        Checkpointer.Hooks.NONE);
  }

  /**
   * O checkpoint gravado por outra instância, ou regravado da WORM depois de uma queda, conta com o
   * {@code created_at} dele, e não com o instante da rodada que o achou.
   */
  @Test
  void aCheckpointFoundInTheDatabaseOrInTheWormCountsWithItsOwnInstant() throws SQLException {
    rig.envelopeWithEvents(PRODUCTION, 1);
    otherInstance().run(PRODUCTION);
    double other = seconds(clock.instant());
    clock.advance(Duration.ofMinutes(3));
    assertThat(rig.checkpointer().run(PRODUCTION).outcome()).isEqualTo(Checkpointer.Outcome.IDLE);
    assertThat(checkpoint(rig.registry, PRODUCTION)).isEqualTo(other);

    clock.advance(Duration.ofHours(1));
    double crashed = seconds(clock.instant());
    Checkpointer crashing =
        rig.checkpointer(
            new Checkpointer.Hooks(
                () -> {},
                () -> {
                  throw new IllegalStateException("crash before the database");
                }));
    assertThatThrownBy(() -> crashing.run(PRODUCTION)).hasMessage("crash before the database");
    clock.advance(Duration.ofMinutes(1));
    Checkpointer.Round restored = rig.checkpointer().run(PRODUCTION);
    assertThat(restored.restored()).isNotNull();
    assertThat(restored.outcome()).isEqualTo(Checkpointer.Outcome.IDLE);
    assertThat(checkpoint(rig.registry, PRODUCTION)).isEqualTo(crashed);
  }

  @Test
  void oneEnvironmentDoesNotAdvanceTheOther() throws Exception {
    clockAheadOfTheDatabase(0);
    rig.envelopeWithEvents(PRODUCTION, 1);
    rig.envelopeWithEvents(SANDBOX, 1);
    rig.checkpointer().run(PRODUCTION);
    rig.conference().run(PRODUCTION);
    double production = seconds(clock.instant());
    double conferred = recorded(ANCHOR_CONFERENCE, PRODUCTION);
    assertThat(checkpoint(rig.registry, PRODUCTION)).isEqualTo(production);
    assertThat(conference(rig.registry, PRODUCTION)).isEqualTo(conferred);
    assertThat(checkpoint(rig.registry, SANDBOX)).isNull();
    assertThat(conference(rig.registry, SANDBOX)).isNull();

    clock.advance(Duration.ofHours(2));
    Thread.sleep(1_100);
    rig.checkpointer().run(SANDBOX);
    rig.conference().run(SANDBOX);
    double sandbox = seconds(clock.instant());
    assertThat(checkpoint(rig.registry, PRODUCTION)).isEqualTo(production);
    assertThat(conference(rig.registry, PRODUCTION)).isEqualTo(conferred);
    assertThat(checkpoint(rig.registry, SANDBOX)).isEqualTo(sandbox);
    assertThat(conference(rig.registry, SANDBOX))
        .isEqualTo(recorded(ANCHOR_CONFERENCE, SANDBOX))
        .isGreaterThan(conferred);
  }

  // Conferência diária

  /** A conferência com alerta também conclui; a que perde a WORM ou o banco no meio, não. */
  @Test
  void theConferenceGaugeAdvancesOnlyWhenTheConferenceFinishes() throws Exception {
    clockAheadOfTheDatabase(0);
    rig.envelopeWithEvents(PRODUCTION, 1);
    rig.checkpointer().run(PRODUCTION);
    AnchorConference conference = rig.conference();
    String key = CheckpointWorm.key(PRODUCTION, 1);

    worm.failReads = true;
    assertThat(conference.run(PRODUCTION).outcome())
        .isEqualTo(AnchorConference.Outcome.WORM_UNAVAILABLE);
    assertThat(conference(rig.registry, PRODUCTION)).as("nunca concluiu").isNull();

    worm.failReads = false;
    clock.advance(Duration.ofDays(1));
    assertThat(conference.run(PRODUCTION).outcome()).isEqualTo(AnchorConference.Outcome.CONFERRED);
    double conferred = recorded(ANCHOR_CONFERENCE, PRODUCTION);
    assertThat(conference(rig.registry, PRODUCTION)).isEqualTo(conferred);

    clock.advance(Duration.ofDays(1));
    Thread.sleep(1_100);
    worm.failRetentionOf(key, 0);
    assertThat(conference.run(PRODUCTION).outcome())
        .isEqualTo(AnchorConference.Outcome.WORM_UNAVAILABLE);
    assertThat(conference(rig.registry, PRODUCTION)).as("WORM fora no meio").isEqualTo(conferred);
    worm.healKeys();

    AnchorConference withoutDatabase =
        new AnchorConference(
            new JdbcAnchorStore(unreachable()),
            rig.worm,
            rig.compliance,
            Duration.ofMinutes(75),
            clock,
            rig.metrics,
            new ControlRuns(rig.worker, clock));
    new AnchorConferenceJob(withoutDatabase, new ControlRuns(rig.worker, clock)).confer();
    assertThat(conference(rig.registry, PRODUCTION)).as("banco fora").isEqualTo(conferred);

    rig.worm = rig.newLocalWorm();
    assertThat(rig.conference().run(PRODUCTION).alerts()).isNotEmpty();
    assertThat(conference(rig.registry, PRODUCTION))
        .as("com alerta também conclui")
        .isEqualTo(recorded(ANCHOR_CONFERENCE, PRODUCTION))
        .isGreaterThan(conferred);
  }

  // Reescrita e ciclo de WAL

  private static KeystoreRewrite rewrite(MeterRegistry registry, DataSource source) {
    return new KeystoreRewrite(source, clock, registry, KeystoreRewrite.DEFAULT_LOCK_TIMEOUT);
  }

  /** Segura a partição: a reescrita dela perde a trava. */
  private static Connection hold(int remainder) throws SQLException {
    Connection holder = keystore.admin();
    holder.setAutoCommit(false);
    try (Statement statement = holder.createStatement()) {
      statement.execute(
          "LOCK TABLE public." + KeystorePartitions.name(remainder) + " IN ACCESS SHARE MODE");
    }
    return holder;
  }

  /**
   * Com a partição 9 presa, a rodada do dia não terminou: nem o gauge da reescrita nem o do ciclo
   * existem. Terminam os dois quando a 9 conclui, a reescrita com o instante dela e o ciclo com o
   * do banco. No dia seguinte, outra partição presa deixa os dois valores onde estavam, e a rodada
   * sem nada a fazer também.
   */
  @ParameterizedTest
  @ValueSource(longs = {0, 500_000, 123_456})
  void theRewriteGaugeAdvancesOnlyWithTheLastPartitionOfTheDay(long micros) throws SQLException {
    clockAheadOfTheDatabase(micros);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry, maintainer);
    assertThat(value(registry, REWRITE_BY_PARTITION, "partition", "0")).isNull();

    try (Connection holder = hold(9)) {
      assertThat(rewrite.run().rewritten()).hasSize(15);
      holder.rollback();
    }
    assertThat(value(registry, REWRITE)).as("falta a partição 9").isNull();
    assertThat(value(registry, WAL_CYCLE)).isNull();
    assertThat(value(registry, REWRITE_BY_PARTITION, "partition", "0"))
        .isEqualTo(seconds(clock.instant()));
    assertThat(value(registry, REWRITE_BY_PARTITION, "partition", "9")).isNull();

    clock.advance(Duration.ofMinutes(15));
    assertThat(rewrite.run().rewritten()).containsExactly(KeystorePartitions.name(9));
    double finished = seconds(clock.instant());
    double cycled = walCycleCompleted();
    assertThat(value(registry, REWRITE)).isEqualTo(finished);
    assertThat(value(registry, WAL_CYCLE)).isEqualTo(cycled);

    clock.advance(Duration.ofMinutes(15));
    assertThat(rewrite.run().rewritten()).as("nada a fazer").isEmpty();
    assertThat(value(registry, REWRITE)).isEqualTo(finished);
    assertThat(value(registry, WAL_CYCLE)).isEqualTo(cycled);

    clock.advance(Duration.ofHours(24));
    try (Connection holder = hold(3)) {
      assertThat(rewrite.run().rewritten()).hasSize(15);
      holder.rollback();
    }
    assertThat(value(registry, REWRITE)).as("rodada interrompida").isEqualTo(finished);
    assertThat(value(registry, WAL_CYCLE)).as("ciclo não pedido").isEqualTo(cycled);

    clock.advance(Duration.ofMinutes(15));
    assertThat(rewrite.run().rewritten()).containsExactly(KeystorePartitions.name(3));
    assertThat(value(registry, REWRITE)).isEqualTo(seconds(clock.instant()));
    assertThat(value(registry, WAL_CYCLE)).isEqualTo(walCycleCompleted());
  }

  /** Um slot segura um segmento antigo: a rodada termina, e o ciclo de WAL não. */
  @Test
  void theWalCycleGaugeStaysWhenTheCycleIsInterrupted() throws SQLException {
    clockAheadOfTheDatabase(500_000);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry, maintainer);
    assertThat(rewrite.run().allRewritten()).isTrue();
    double first = walCycleCompleted();

    keystore.executeAsAdmin("SELECT pg_create_physical_replication_slot('" + SLOT + "', true)");
    clock.advance(Duration.ofHours(24));
    KeystoreRewrite.Round retained = rewrite.run();
    assertThat(retained.walCycle().orElseThrow().outcome())
        .isEqualTo(KeystoreWalCycle.Outcome.RETAINED);
    assertThat(value(registry, REWRITE)).isEqualTo(seconds(clock.instant()));
    assertThat(value(registry, WAL_CYCLE)).as("ciclo sem concluir").isEqualTo(first);

    clock.advance(Duration.ofMinutes(5));
    assertThat(rewrite.run().walCycle().orElseThrow().outcome())
        .isEqualTo(KeystoreWalCycle.Outcome.WAITING_RETRY);
    assertThat(value(registry, WAL_CYCLE)).as("ciclo à espera").isEqualTo(first);
  }

  @Test
  void aKeystoreThatDoesNotAnswerPublishesNothing() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    rewrite(registry, unreachable()).run();

    for (String name : List.of(REWRITE, REWRITE_BY_PARTITION, WAL_CYCLE)) {
      assertThat(registry.find(name).gauges()).as(name).isEmpty();
    }
  }

  // Verificador de destruição

  /**
   * Pela tarefa agendada, sem erro, com ou sem achado, o valor é o instante que o banco gravou. A
   * leitura que falha em qualquer das fontes, ou na cobrança extra, não o avança. É sempre o mesmo
   * verificador: um segundo no mesmo registro não teria o gauge dele publicado, e o caso passaria
   * sem provar nada.
   */
  @Test
  void theVerifierGaugeAdvancesOnlyWhenEverySourceWasRead() throws Exception {
    clockAheadOfTheDatabase(0);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    PGSimpleDataSource keys = keystore("ks_app");
    PGSimpleDataSource main = new PGSimpleDataSource();
    main.setUrl(MAIN.getJdbcUrl());
    main.setUser("app_worker");
    main.setPassword(rig.db.database.passwordOf("app_worker"));
    SwitchableWorm tombstones = new SwitchableWorm(new VersionAppendingWorm());
    AtomicBoolean eventsDown = new AtomicBoolean();
    DestructionVerifier verifier =
        new DestructionVerifier(
            new JdbcSignerKeyRepository(keys),
            new JdbcSignerKeyTombstoneRepository(main),
            tombstones,
            registry,
            clock,
            List.of(read -> {
              if (eventsDown.get()) {
                throw new IllegalStateException("events unavailable");
              }
              return Map.of();
            }));
    KeyMaintenanceSchedules schedules = scheduled(registry, verifier);
    assertThat(value(registry, VERIFIER)).as("antes da primeira").isNull();

    schedules.verifyDestructions();
    double passed = recorded(DESTRUCTION_VERIFIER, ControlRuns.ALL);
    assertThat(value(registry, VERIFIER)).isEqualTo(passed);

    clock.advance(Duration.ofDays(1));
    Thread.sleep(1_100);
    tombstones.failReads = true;
    assertThatThrownBy(verifier::verify).isInstanceOf(RuntimeException.class);
    schedules.verifyDestructions();
    assertThat(value(registry, VERIFIER)).as("WORM fora").isEqualTo(passed);
    tombstones.failReads = false;

    main.setUrl(DEAD);
    assertThatThrownBy(verifier::verify).isInstanceOf(RuntimeException.class);
    schedules.verifyDestructions();
    assertThat(value(registry, VERIFIER)).as("banco principal fora").isEqualTo(passed);
    main.setUrl(MAIN.getJdbcUrl());

    keys.setUrl(DEAD);
    assertThatThrownBy(verifier::verify).isInstanceOf(RuntimeException.class);
    schedules.verifyDestructions();
    assertThat(value(registry, VERIFIER)).as("keystore fora").isEqualTo(passed);
    keys.setUrl(keystore.jdbcUrl());

    eventsDown.set(true);
    assertThatThrownBy(verifier::verify).hasMessage("events unavailable");
    schedules.verifyDestructions();
    assertThat(value(registry, VERIFIER)).as("cobrança extra fora").isEqualTo(passed);
    eventsDown.set(false);

    UUID onlyInMain = UUID.randomUUID();
    new JdbcSignerKeyTombstoneRepository(main)
        .insertIfAbsent(new Tombstone(onlyInMain, clock.instant(), DestructionReason.RETENTION));
    try {
      assertThat(verifier.verify().passed()).isFalse();
      schedules.verifyDestructions();
      assertThat(value(registry, VERIFIER))
          .as("com achado também conclui")
          .isEqualTo(recorded(DESTRUCTION_VERIFIER, ControlRuns.ALL))
          .isGreaterThan(passed);
    } finally {
      rig.db.attack(admin -> {
        try (Statement statement = admin.createStatement()) {
          statement.execute(
              "DELETE FROM public.signer_key_tombstone WHERE key_ref = '" + onlyInMain + "'");
        }
        return null;
      });
    }
  }

  private static KeyMaintenanceSchedules scheduled(
      MeterRegistry registry, DestructionVerifier verifier) {
    return new KeyMaintenanceSchedules(
        rewrite(registry, maintainer), verifier, new ControlRuns(rig.worker, clock));
  }

  // Depois de uma subida

  private static ConfigurableApplicationContext worker(String keystoreUrl) throws SQLException {
    return new SpringApplicationBuilder(WorkerApplication.class)
        .profiles("worker", "test")
        .initializers(KeystoreTestSupport.inMemoryKms())
        .web(WebApplicationType.NONE)
        .bannerMode(Banner.Mode.OFF)
        .run(
            "--spring.autoconfigure.exclude=",
            "--spring.flyway.enabled=false",
            "--spring.datasource.url=" + MAIN.getJdbcUrl(),
            "--spring.datasource.username=app_worker",
            "--spring.datasource.password=" + rig.db.database.passwordOf("app_worker"),
            "--okei.environment=test",
            "--okei.jobs.enabled=false",
            "--okei.keystore.datasource.url=" + keystoreUrl,
            "--okei.keystore.datasource.username=ks_app",
            "--okei.keystore.datasource.password=" + keystore.passwordOf("ks_app"),
            "--okei.keystore.maintenance.username=ks_maintainer",
            "--okei.keystore.maintenance.password=" + keystore.passwordOf("ks_maintainer"));
  }

  /** As séries de instante de conclusão do registro, com os rótulos. */
  private static Set<String> series(MeterRegistry registry) {
    return registry.getMeters().stream()
        .map(meter -> meter.getId())
        .filter(id -> id.getName().endsWith(".last.success"))
        .map(id ->
            id.getName()
                + id.getTags().stream()
                    .map(Tag::getValue)
                    .collect(Collectors.joining(",", "{", "}")))
        .collect(Collectors.toSet());
  }

  /** Sem nada gravado, nenhuma série existe; a primeira conclusão de cada controle cria a dele. */
  @Test
  void afterTheFirstStartNoSeriesExistsUntilTheControlFinishes() throws SQLException {
    clockAheadOfTheDatabase(0);
    try (ConfigurableApplicationContext context = worker(keystore.jdbcUrl())) {
      MeterRegistry registry = context.getBean(MeterRegistry.class);
      assertThat(series(registry)).isEmpty();

      context.getBean(AnchorConference.class).run(SANDBOX);
      assertThat(series(registry)).containsExactly(CONFERENCE + "{sandbox}");
      context.getBean(KeyMaintenanceSchedules.class).verifyDestructions();
      assertThat(series(registry))
          .containsExactlyInAnyOrder(CONFERENCE + "{sandbox}", VERIFIER + "{}");
      context.getBean(KeystoreRewrite.class).run();
      assertThat(series(registry))
          .contains(REWRITE + "{}", WAL_CYCLE + "{}")
          .containsAll(
              IntStream.range(0, 16)
                  .mapToObj(remainder -> REWRITE_BY_PARTITION + "{" + remainder + "}")
                  .toList())
          .hasSize(20);
      assertThat(value(registry, CONFERENCE)).isEqualTo(recorded(ANCHOR_CONFERENCE, SANDBOX));
      assertThat(value(registry, VERIFIER))
          .isEqualTo(recorded(DESTRUCTION_VERIFIER, ControlRuns.ALL));
    }
  }

  /**
   * Um dia parado: depois da subida, antes de qualquer rodada, cada controle mostra o instante
   * gravado, com a idade de um dia. As do ciclo, da conferência e do verificador são do banco, e a
   * fixture as grava. O ambiente que nunca conferiu continua sem série.
   */
  @Test
  void afterARestartTheGaugesShowWhatThePersistedStateKnows() throws SQLException {
    rig.envelopeWithEvents(PRODUCTION, 1);
    rig.checkpointer().run(PRODUCTION);
    rig.conference().run(PRODUCTION);
    double anchored = seconds(clock.instant());
    clock.advance(Duration.ofMinutes(10));
    assertThat(rewrite(new SimpleMeterRegistry(), maintainer).run().allRewritten()).isTrue();
    double rewritten = seconds(clock.instant());
    clock.advance(Duration.ofDays(1));
    keystore.setWalCycle("NULL", "statement_timestamp() - interval '1 day'");
    runs.concludedAgo(ANCHOR_CONFERENCE, PRODUCTION, "1 day");
    runs.concludedAgo(DESTRUCTION_VERIFIER, ControlRuns.ALL, "1 day");
    clockAheadOfTheDatabase(0);

    try (ConfigurableApplicationContext context = worker(keystore.jdbcUrl())) {
      MeterRegistry registry = context.getBean(MeterRegistry.class);
      assertThat(checkpoint(registry, PRODUCTION)).isEqualTo(anchored);
      assertThat(checkpoint(registry, SANDBOX)).isNull();
      assertThat(value(registry, REWRITE)).isEqualTo(rewritten);
      assertThat(value(registry, WAL_CYCLE)).isEqualTo(walCycleCompleted());
      assertThat(conference(registry, PRODUCTION))
          .isEqualTo(recorded(ANCHOR_CONFERENCE, PRODUCTION));
      assertThat(conference(registry, SANDBOX)).isNull();
      assertThat(value(registry, VERIFIER))
          .isEqualTo(recorded(DESTRUCTION_VERIFIER, ControlRuns.ALL));
    }
  }

  /**
   * Subida no meio de uma rodada do dia: metade das partições já é de hoje. O valor é o da partição
   * mais antiga, e não o da mais nova. Com uma partição sem reescrita nenhuma, a série não existe.
   */
  @Test
  void afterARestartInTheMiddleOfARoundTheOldestPartitionCounts() throws SQLException {
    Instant yesterday = clock.instant().minus(Duration.ofHours(25));
    keystore.executeAsAdmin(
        "UPDATE public.signer_key_rewrite SET last_success_at = timestamptz '" + yesterday + "'");
    keystore.executeAsAdmin(
        "UPDATE public.signer_key_rewrite SET last_success_at = timestamptz '"
            + clock.instant()
            + "' WHERE partition_remainder < 8");
    try (ConfigurableApplicationContext context = worker(keystore.jdbcUrl())) {
      assertThat(value(context.getBean(MeterRegistry.class), REWRITE))
          .isEqualTo(seconds(yesterday));
    }

    keystore.executeAsAdmin(
        "UPDATE public.signer_key_rewrite SET last_success_at = NULL"
            + " WHERE partition_remainder = 5");
    try (ConfigurableApplicationContext context = worker(keystore.jdbcUrl())) {
      MeterRegistry registry = context.getBean(MeterRegistry.class);
      assertThat(value(registry, REWRITE)).isNull();
      assertThat(value(registry, REWRITE_BY_PARTITION, "partition", "5")).isNull();
      assertThat(value(registry, REWRITE_BY_PARTITION, "partition", "4"))
          .isEqualTo(seconds(clock.instant()));
    }
  }

  /** O keystore fora do ar na subida não a impede: as séries dele ficam ausentes. */
  @Test
  void anUnreachableKeystoreAtStartupLeavesItsSeriesAbsent() throws SQLException {
    try (ConfigurableApplicationContext context = worker(DEAD)) {
      assertThat(series(context.getBean(MeterRegistry.class))).isEmpty();
    }
  }

  /**
   * O último checkpoint tem data de amanhã: até lá nenhum outro é devido, e a âncora fica parada.
   * Nem a rodada nem a subida publicam esse instante, que pareceria recente.
   */
  @Test
  void aCheckpointDatedInTheFutureIsNeverPublished() throws SQLException {
    rig.envelopeWithEvents(PRODUCTION, 1);
    clock.advance(Duration.ofDays(1));
    assertThat(otherInstance().run(PRODUCTION).outcome()).isEqualTo(Checkpointer.Outcome.WRITTEN);
    clock.advance(Duration.ofDays(-1));

    assertThat(rig.checkpointer().run(PRODUCTION).outcome()).isEqualTo(Checkpointer.Outcome.IDLE);
    assertThat(checkpoint(rig.registry, PRODUCTION)).as("rodada").isNull();
    assertThat(anomalies(rig.registry, "checkpoint")).isEqualTo(1);
    try (ConfigurableApplicationContext context = worker(keystore.jdbcUrl())) {
      assertThat(checkpoint(context.getBean(MeterRegistry.class), PRODUCTION))
          .as("subida")
          .isNull();
    }
  }

  // Relógio adiantado e corrigido

  /** Execuções do controle que acharam um instante gravado no futuro. */
  private static double anomalies(MeterRegistry registry, String control) {
    return registry
        .get("okei.security.control.clock.anomaly")
        .tag("control", control)
        .counter()
        .count();
  }

  /**
   * Checkpoint gravado com o relógio 30 dias adiantado. Corrigido o relógio, nenhum outro é devido
   * até aquela data, e o gauge mostra a parada: o valor é o instante verdadeiro da gravação, com a
   * idade crescendo pelo relógio monotônico.
   */
  @Test
  void aCheckpointWrittenWithTheClockAheadShowsItsTrueAgeAfterTheCorrection() throws SQLException {
    MockClock monotonic = new MockClock();
    rig.registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, monotonic);
    rig.metrics = new AnchorMetrics(rig.registry, clock);
    rig.envelopeWithEvents(PRODUCTION, 1);
    Instant truth = clock.instant();
    clock.advance(Duration.ofDays(30));
    assertThat(rig.checkpointer().run(PRODUCTION).outcome())
        .isEqualTo(Checkpointer.Outcome.WRITTEN);
    clock.set(truth);
    rig.envelopeWithEvents(PRODUCTION, 1);

    for (int hour = 1; hour <= 3; hour++) {
      clock.advance(Duration.ofHours(1));
      monotonic.add(Duration.ofHours(1));
      assertThat(rig.checkpointer().run(PRODUCTION).outcome()).isEqualTo(Checkpointer.Outcome.IDLE);
      assertThat(checkpoint(rig.registry, PRODUCTION)).isEqualTo(seconds(truth));
      assertThat(anomalies(rig.registry, "checkpoint")).isEqualTo(hour);
    }
  }

  /**
   * O instante da conferência e o do verificador são do banco: com o relógio da aplicação 30 dias
   * adiantado, e depois corrigido, o gauge mostra o instante gravado e nada conta como anomalia.
   */
  @Test
  void theConferenceAndTheVerifierDoNotFollowTheApplicationClock() throws SQLException {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeyMaintenanceSchedules schedules =
        scheduled(
            registry,
            new DestructionVerifier(
                new JdbcSignerKeyRepository(keystore("ks_app")),
                new JdbcSignerKeyTombstoneRepository(rig.worker),
                new VersionAppendingWorm(),
                registry,
                clock,
                List.of()));
    AnchorConference conference = rig.conference();
    clockAheadOfTheDatabase(0);
    Instant corrected = clock.instant();
    clock.advance(Duration.ofDays(30));
    for (int run = 1; run <= 2; run++) {
      conference.run(PRODUCTION);
      schedules.verifyDestructions();
      assertThat(conference(rig.registry, PRODUCTION))
          .isEqualTo(recorded(ANCHOR_CONFERENCE, PRODUCTION));
      assertThat(value(registry, VERIFIER))
          .isEqualTo(recorded(DESTRUCTION_VERIFIER, ControlRuns.ALL));
      clock.set(corrected);
    }
    assertThat(anomalies(rig.registry, "conference")).isZero();
    assertThat(anomalies(registry, "destruction_verifier")).isZero();
  }

  /**
   * Conclusões gravadas com o relógio do banco 30 dias adiantado: na subida não são publicadas e
   * contam como anomalia. A conclusão seguinte corrige a linha e cria a série.
   */
  @Test
  void aConclusionDatedInTheFutureIsNotPublishedAndTheNextOneCorrectsIt() throws SQLException {
    clockAheadOfTheDatabase(0);
    runs.concludedAgo(ANCHOR_CONFERENCE, SANDBOX, "-30 days");
    runs.concludedAgo(DESTRUCTION_VERIFIER, ControlRuns.ALL, "-30 days");
    try (ConfigurableApplicationContext context = worker(keystore.jdbcUrl())) {
      MeterRegistry registry = context.getBean(MeterRegistry.class);
      assertThat(series(registry)).isEmpty();
      assertThat(anomalies(registry, "conference")).isEqualTo(1);
      assertThat(anomalies(registry, "destruction_verifier")).isEqualTo(1);

      context.getBean(AnchorConference.class).run(SANDBOX);
      context.getBean(KeyMaintenanceSchedules.class).verifyDestructions();
      assertThat(runs.row(ANCHOR_CONFERENCE, SANDBOX).orElseThrow().secondsAgo())
          .isBetween(0.0, 60.0);
      assertThat(conference(registry, SANDBOX)).isEqualTo(recorded(ANCHOR_CONFERENCE, SANDBOX));
      assertThat(value(registry, VERIFIER))
          .isEqualTo(recorded(DESTRUCTION_VERIFIER, ControlRuns.ALL));
      assertThat(anomalies(registry, "conference")).isEqualTo(1);
      assertThat(anomalies(registry, "destruction_verifier")).isEqualTo(1);
    }
  }

  /**
   * Rodada da reescrita com o relógio 30 dias adiantado. Depois da correção, o tempo decorrido é
   * negativo: as 16 partições são reescritas de novo na primeira rodada, e os gauges ficam em
   * agora, sem passar pelo futuro. O instante do ciclo de WAL é do banco e não sofre com o relógio
   * errado: nenhuma anomalia dele. A rodada seguinte já não tem nada a fazer.
   */
  @Test
  void theRewriteAndTheWalCycleRunAgainAfterTheClockIsCorrected() throws SQLException {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry, maintainer);
    clockAheadOfTheDatabase(0);
    Instant truth = clock.instant();
    clock.advance(Duration.ofDays(30));
    assertThat(rewrite.run().allRewritten()).isTrue();
    assertThat(value(registry, WAL_CYCLE)).isEqualTo(walCycleCompleted());

    clock.set(truth.plus(Duration.ofMinutes(15)));
    for (String name : List.of(REWRITE, WAL_CYCLE)) {
      assertThat(value(registry, name)).as(name).isLessThanOrEqualTo(seconds(clock.instant()));
    }
    KeystoreRewrite.Round corrected = rewrite.run();
    assertThat(corrected.allRewritten()).isTrue();
    assertThat(corrected.overdue()).isEmpty();
    assertThat(corrected.walCycle().orElseThrow().outcome())
        .isEqualTo(KeystoreWalCycle.Outcome.COMPLETED);
    double now = seconds(clock.instant());
    assertThat(value(registry, REWRITE)).isEqualTo(now);
    assertThat(value(registry, REWRITE_BY_PARTITION, "partition", "0")).isEqualTo(now);
    assertThat(value(registry, WAL_CYCLE)).isEqualTo(walCycleCompleted());
    assertThat(anomalies(registry, "keystore_rewrite")).isEqualTo(1);
    assertThat(anomalies(registry, "keystore_wal_cycle")).isZero();

    clock.advance(Duration.ofMinutes(15));
    assertThat(rewrite.run().rewritten()).isEmpty();
    assertThat(value(registry, REWRITE)).isEqualTo(now);
    assertThat(anomalies(registry, "keystore_rewrite")).isEqualTo(1);
    assertThat(anomalies(registry, "keystore_wal_cycle")).isZero();
  }

  /**
   * Estado do keystore datado do futuro, na subida: nada dele é publicado, a anomalia conta, e a
   * primeira rodada refaz tudo. A partição que não consegue ser reescrita fica em atraso na hora,
   * porque a data dela não diz quando foi a última.
   */
  @Test
  void aKeystoreStateDatedInTheFutureIsNotPublishedAndIsDoneAgain() throws SQLException {
    clockAheadOfTheDatabase(0);
    Instant future = clock.instant().plus(Duration.ofDays(30));
    keystore.executeAsAdmin(
        "UPDATE public.signer_key_rewrite SET last_success_at = timestamptz '" + future + "'");
    keystore.setWalCycle("NULL", "statement_timestamp() + interval '30 days'");
    try (ConfigurableApplicationContext context = worker(keystore.jdbcUrl())) {
      MeterRegistry registry = context.getBean(MeterRegistry.class);
      assertThat(series(registry)).isEmpty();
      assertThat(anomalies(registry, "keystore_rewrite")).isEqualTo(1);
      assertThat(anomalies(registry, "keystore_wal_cycle")).isEqualTo(1);

      KeystoreRewrite rewrite = context.getBean(KeystoreRewrite.class);
      try (Connection holder = hold(9)) {
        KeystoreRewrite.Round round = rewrite.run();
        assertThat(round.rewritten()).hasSize(15);
        assertThat(round.overdue()).containsExactly("9");
        holder.rollback();
      }
      assertThat(value(registry, REWRITE)).as("falta a partição 9").isNull();
      clock.advance(Duration.ofMinutes(15));
      KeystoreRewrite.Round done = rewrite.run();
      assertThat(done.rewritten()).containsExactly(KeystorePartitions.name(9));
      assertThat(done.overdue()).isEmpty();
      assertThat(value(registry, REWRITE)).isEqualTo(seconds(clock.instant()));
      assertThat(value(registry, WAL_CYCLE)).isEqualTo(walCycleCompleted());
    }
  }

  /**
   * Ciclo de WAL que falhou com o relógio da aplicação adiantado: corrigido o relógio, a nova
   * tentativa não espera a data errada. O pedido tem a hora do banco e não fica em atraso por isso.
   */
  @Test
  void aWalCycleThatFailedWithTheClockAheadIsRetried() throws SQLException {
    clockAheadOfTheDatabase(0);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry, maintainer);
    keystore.executeAsAdmin("SELECT pg_create_physical_replication_slot('" + SLOT + "', true)");
    Instant truth = clock.instant();
    clock.advance(Duration.ofDays(30));
    KeystoreWalCycle.Result ahead = rewrite.run().walCycle().orElseThrow();
    assertThat(ahead.outcome()).isEqualTo(KeystoreWalCycle.Outcome.RETAINED);
    assertThat(ahead.overdue()).isFalse();

    clock.set(truth.plus(Duration.ofMinutes(1)));
    KeystoreWalCycle.Result corrected = rewrite.run().walCycle().orElseThrow();
    assertThat(corrected.outcome()).isEqualTo(KeystoreWalCycle.Outcome.RETAINED);
    assertThat(corrected.overdue()).isFalse();
    assertThat(value(registry, WAL_CYCLE)).isNull();

    keystore.executeAsAdmin("SELECT pg_drop_replication_slot('" + SLOT + "')");
    clock.advance(Duration.ofMinutes(15));
    KeystoreWalCycle.Result done = rewrite.run().walCycle().orElseThrow();
    assertThat(done.outcome()).isEqualTo(KeystoreWalCycle.Outcome.COMPLETED);
    assertThat(done.overdue()).isFalse();
    assertThat(value(registry, WAL_CYCLE)).isEqualTo(walCycleCompleted());
  }

  // Diferença de relógio entre instâncias, dentro e além da tolerância de um minuto

  /**
   * O estado das 16 partições, gravado por outra instância com o relógio tanto à frente, e o do
   * ciclo de WAL, gravado pelo banco com o mesmo tanto à frente da hora de agora.
   */
  private static void keystoreRoundAhead(long millis) {
    Instant at = clock.instant().plusMillis(millis);
    keystore.executeAsAdmin(
        "UPDATE public.signer_key_rewrite SET last_success_at = timestamptz '"
            + at
            + "', last_attempt_at = timestamptz '"
            + at
            + "'");
    keystore.setWalCycle("NULL", "statement_timestamp() + interval '" + millis + " milliseconds'");
  }

  /** Meio segundo, ou um minuto exato, à frente: a rodada não refaz nada e nada é anomalia. */
  @ParameterizedTest
  @ValueSource(longs = {500, 60_000})
  void aSmallSkewBetweenInstancesDoesNotRepeatTheRewrite(long millis) throws SQLException {
    SimpleMeterRegistry registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, new MockClock());
    KeystoreRewrite rewrite = rewrite(registry, maintainer);
    clockAheadOfTheDatabase(0);
    keystoreRoundAhead(millis);

    KeystoreRewrite.Round round = rewrite.run();

    assertThat(round.rewritten()).isEmpty();
    assertThat(round.overdue()).isEmpty();
    assertThat(anomalies(registry, "keystore_rewrite")).isZero();
    assertThat(anomalies(registry, "keystore_wal_cycle")).isZero();
    assertThat(value(registry, REWRITE)).isEqualTo(seconds(clock.instant()));
    assertThat(value(registry, WAL_CYCLE)).isEqualTo(walCycleCompleted());
  }

  @Test
  void twoMinutesAheadIsAnAnomalyAndTheRewriteRuns() throws SQLException {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry, maintainer);
    clockAheadOfTheDatabase(0);
    keystoreRoundAhead(120_000);

    KeystoreRewrite.Round round = rewrite.run();

    assertThat(round.allRewritten()).isTrue();
    assertThat(round.rewritten()).hasSize(16);
    assertThat(anomalies(registry, "keystore_rewrite")).isEqualTo(1);
    assertThat(anomalies(registry, "keystore_wal_cycle")).isEqualTo(1);
  }

  /**
   * Checkpoint gravado com o relógio 200 ms à frente, e conferência com o do banco meio segundo à
   * frente do da aplicação. Com dois minutos, a conferência conta a anomalia.
   */
  @Test
  void aSmallSkewIsNotAnAnomalyOfTheCheckpointNorOfTheConference() throws SQLException {
    rig.envelopeWithEvents(PRODUCTION, 1);
    clock.advance(Duration.ofMillis(200));
    assertThat(otherInstance().run(PRODUCTION).outcome()).isEqualTo(Checkpointer.Outcome.WRITTEN);
    clock.advance(Duration.ofMillis(-200));
    assertThat(rig.checkpointer().run(PRODUCTION).outcome()).isEqualTo(Checkpointer.Outcome.IDLE);
    assertThat(anomalies(rig.registry, "checkpoint")).isZero();
    assertThat(checkpoint(rig.registry, PRODUCTION)).isEqualTo(seconds(clock.instant()));

    AnchorConference conference = rig.conference();
    clock.set(Instant.now().minusMillis(500));
    conference.run(PRODUCTION);
    conference.run(PRODUCTION);
    assertThat(anomalies(rig.registry, "conference")).isZero();
    clock.advance(Duration.ofMinutes(-2));
    conference.run(PRODUCTION);
    assertThat(anomalies(rig.registry, "conference")).isEqualTo(1);
  }

  /** Dois minutos à frente, o checkpoint não é publicado e conta como anomalia. */
  @Test
  void aCheckpointTwoMinutesAheadIsAnAnomaly() throws SQLException {
    rig.envelopeWithEvents(PRODUCTION, 1);
    clock.advance(Duration.ofMinutes(2));
    assertThat(otherInstance().run(PRODUCTION).outcome()).isEqualTo(Checkpointer.Outcome.WRITTEN);
    clock.advance(Duration.ofMinutes(-2));

    rig.checkpointer().run(PRODUCTION);

    assertThat(anomalies(rig.registry, "checkpoint")).isEqualTo(1);
    assertThat(checkpoint(rig.registry, PRODUCTION)).isNull();
  }

  /** Worker com o relógio do teste, sem laço de tarefas: cada controle é chamado pelo bean. */
  @EnableAutoConfiguration
  static class WorkerApplication {

    @Bean
    Clock clock() {
      return clock;
    }

    @Bean
    UuidV7Generator uuidV7Generator(Clock clock) {
      return new UuidV7Generator(clock);
    }

    @Bean
    LockProvider testLockProvider() {
      return configuration -> Optional.empty();
    }

    @Bean
    WormPort testWorm() {
      return new VersionAppendingWorm();
    }
  }
}
