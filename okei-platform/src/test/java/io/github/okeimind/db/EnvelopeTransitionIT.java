package io.github.okeimind.db;

import static io.github.okeimind.db.EnvelopeFixtures.PRODUCTION;
import static io.github.okeimind.db.EnvelopeFixtures.openAccount;
import static io.github.okeimind.db.EnvelopeFixtures.strings;
import static io.github.okeimind.db.EnvelopeFixtures.update;
import static io.github.okeimind.db.StatePaths.STATES;
import static io.github.okeimind.db.StatePaths.attempt;
import static io.github.okeimind.db.StatePaths.rowOf;
import static io.github.okeimind.db.StatePaths.snapshot;
import static io.github.okeimind.db.StatePaths.walkTo;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.EnvelopeFixtures.Ids;
import io.github.okeimind.db.EnvelopeFixtures.Tenant;
import io.github.okeimind.envelopes.internal.EnvelopeRepository;
import io.github.okeimind.envelopes.state.EnvelopeStatus;
import io.github.okeimind.shared.UuidV7Generator;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O banco impõe as quatro máquinas de estado por gatilho, contra o papel real de runtime com SQL
 * direto: toda mudança de estado fora da tabela é recusada com {@code EN001} e não muda a linha,
 * toda transição permitida passa; entrar em {@code concluding} sem o instante, apagar {@code
 * concluding_at} na ida a {@code completed}, gravar um instante incoerente com o estado ou voltar
 * {@code status_changed_at} no tempo é recusado com {@code EN002}. A concorrência entre
 * cancelamento e conclusão do mesmo envelope deixa exatamente um vencedor.
 *
 * <p>Os instantes vêm de um relógio simulado em segundo inteiro, em {@code .500} e em
 * microssegundos.
 */
@Testcontainers
class EnvelopeTransitionIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static final Instant START = Instant.parse("2026-12-12T10:00:00Z");
  private static final UuidV7Generator IDS =
      new UuidV7Generator(Clock.fixed(START, ZoneOffset.UTC));

  private static final UUID ORG = IDS.next();
  private static final UUID ACCOUNT = IDS.next();
  private static final Tenant TENANT = new Tenant(ORG, ACCOUNT, PRODUCTION);

  /** Relógio em segundo inteiro, em .500 e em microssegundos. */
  private static final List<Instant> CLOCKS =
      List.of(
          START,
          Instant.parse("2026-12-12T10:00:00.500Z"),
          Instant.parse("2026-12-12T10:00:00.123456Z"));

  /** Volume do estresse de concorrência, fixo. */
  private static final int ROUNDS = 200;

  private static final int THREADS = 16;
  private static final int RUNS = 3;

  private static MigratedPostgres database;
  private static UUID location;

  @BeforeAll
  static void migrate() throws SQLException {
    database = MigratedPostgres.migrate(POSTGRES);
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, ORG, "org", START);
      TenantFixtures.createAccount(admin, ACCOUNT, ORG, PRODUCTION, "account", START);
      location = EnvelopeFixtures.storageLocation(admin, PRODUCTION);
    }
  }

  // Todos os pares

  static Stream<Arguments> everyPair() {
    List<Arguments> pairs = new ArrayList<>();
    for (String machine : List.of("envelope", "document", "signer", "signing_link")) {
      for (String from : STATES.get(machine)) {
        for (String to : STATES.get(machine)) {
          if (!from.equals(to)) {
            pairs.add(Arguments.of(machine, from, to));
          }
        }
      }
    }
    return pairs.stream();
  }

  /** Pares permitidos, os mesmos da máquina em Java. */
  private static final List<String> ALLOWED =
      List.of(
          "envelope in_progress concluding",
          "envelope in_progress refused",
          "envelope in_progress expired",
          "envelope in_progress canceled",
          "envelope concluding completed",
          "document pending sealing",
          "document pending no_final",
          "document sealing completed",
          "signer pending viewed",
          "signer pending signed",
          "signer pending refused",
          "signer pending canceled",
          "signer viewed signed",
          "signer viewed refused",
          "signer viewed canceled",
          "signing_link active blocked",
          "signing_link active replaced",
          "signing_link active read_only",
          "signing_link active inactive",
          "signing_link blocked active",
          "signing_link blocked replaced",
          "signing_link blocked inactive",
          "signing_link read_only inactive");

  @ParameterizedTest(name = "{0} {1} -> {2}")
  @MethodSource("everyPair")
  void everyPairIsAcceptedOnlyWhenTheTableHasIt(String machine, String from, String to)
      throws SQLException {
    boolean allowed = ALLOWED.contains(machine + " " + from + " " + to);
    for (Instant clock : CLOCKS) {
      try (Connection api = database.connectAs("app_api")) {
        api.setAutoCommit(false);
        try {
          openAccount(api, TENANT);
          Ids ids = EnvelopeFixtures.insertAll(api, IDS, location, TENANT, clock);
          UUID row = rowOf(machine, ids);
          Instant at = walkTo(api, machine, ids, from, clock).plusSeconds(1);
          String before = snapshot(api, machine, row);

          String result = attempt(api, machine, row, to, at);

          assertThat(result).as(clock.toString()).isEqualTo(allowed ? "ok" : "EN001");
          if (allowed && machine.equals("envelope")) {
            assertThat(
                    strings(
                        api,
                        "SELECT status_changed_at = ? FROM public.envelope WHERE id = ?",
                        at,
                        row))
                .containsExactly("t");
          }
          if (!allowed) {
            assertThat(snapshot(api, machine, row)).isEqualTo(before);
          }
        } finally {
          api.rollback();
        }
      }
    }
  }

  /** O {@code app_worker} recebe a mesma recusa nas colunas em que tem grant. */
  @ParameterizedTest(name = "{0} {1} -> {2}")
  @MethodSource("everyPair")
  void workerGetsTheSameVerdict(String machine, String from, String to) throws SQLException {
    if (machine.equals("signer") && !to.equals("canceled")) {
      return;
    }
    boolean allowed = ALLOWED.contains(machine + " " + from + " " + to);
    Ids ids;
    Instant at;
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      ids = EnvelopeFixtures.insertAll(admin, IDS, location, TENANT, START);
      at = walkTo(admin, machine, ids, from, START).plusSeconds(1);
      admin.commit();
    }
    try (Connection worker = database.connectAs("app_worker")) {
      worker.setAutoCommit(false);
      try {
        openAccount(worker, TENANT);
        assertThat(attempt(worker, machine, rowOf(machine, ids), to, at))
            .isEqualTo(allowed ? "ok" : "EN001");
      } finally {
        worker.rollback();
      }
    }
  }

  // Casos nomeados

  @Test
  void skippingConcludingIsRefused() throws SQLException {
    assertThat(envelopeAttempt("in_progress", "completed")).isEqualTo("EN001");
  }

  @ParameterizedTest
  @ValueSource(strings = {"canceled", "expired", "refused"})
  void concludingAcceptsNoEndingButCompletion(String to) throws SQLException {
    assertThat(envelopeAttempt("concluding", to)).isEqualTo("EN001");
  }

  @ParameterizedTest
  @ValueSource(strings = {"completed", "refused", "expired", "canceled"})
  void terminalEnvelopeIsNotReopened(String from) throws SQLException {
    assertThat(envelopeAttempt(from, "in_progress")).isEqualTo("EN001");
  }

  @Test
  void enteringConcludingWithoutTheInstantIsRefused() throws SQLException {
    assertThat(
            envelopeSql(
                "in_progress",
                "UPDATE public.envelope SET status = 'concluding', status_changed_at = ?"
                    + " WHERE id = ?"))
        .isEqualTo("EN002");
  }

  @Test
  void erasingConcludingAtOnTheWayToCompletedIsRefused() throws SQLException {
    assertThat(
            envelopeSql(
                "concluding",
                "UPDATE public.envelope SET status = 'completed', status_changed_at = ?,"
                    + " concluded_at = status_changed_at + interval '1 second',"
                    + " concluding_at = NULL WHERE id = ?"))
        .isEqualTo("EN002");
    assertThat(
            envelopeSql(
                "concluding",
                "UPDATE public.envelope SET status = 'completed', status_changed_at = ?,"
                    + " concluded_at = ?, concluding_at = concluding_at - interval '1 second'"
                    + " WHERE id = ?"))
        .as("concluding_at alterado")
        .isEqualTo("EN002");
  }

  @Test
  void incoherentStatusAndInstantAreRefused() throws SQLException {
    // Instante do novo estado diferente de status_changed_at.
    assertThat(
            envelopeSql(
                "in_progress",
                "UPDATE public.envelope SET status = 'canceled', status_changed_at = ?,"
                    + " canceled_at = status_changed_at WHERE id = ?"))
        .isEqualTo("EN002");
    // Instante de outro estado gravado junto.
    assertThat(
            envelopeSql(
                "in_progress",
                "UPDATE public.envelope SET status = 'canceled', status_changed_at = ?,"
                    + " canceled_at = ?, refused_at = ? WHERE id = ?"))
        .isEqualTo("EN002");
    // Instante gravado sem mudar o estado.
    assertThat(
            envelopeSql("in_progress", "UPDATE public.envelope SET canceled_at = ? WHERE id = ?"))
        .isEqualTo("EN002");
    // Instante terminal trocado depois da transição.
    assertThat(envelopeSql("canceled", "UPDATE public.envelope SET canceled_at = ? WHERE id = ?"))
        .isEqualTo("EN002");
  }

  @Test
  void statusChangedAtNeverGoesBack() throws SQLException {
    assertThat(
            envelopeSql(
                "concluding",
                "UPDATE public.envelope SET status = 'completed',"
                    + " status_changed_at = concluding_at - interval '1 microsecond',"
                    + " concluded_at = concluding_at - interval '1 microsecond'"
                    + " WHERE id = ? AND ? IS NOT NULL"))
        .isEqualTo("EN002");
    // Controle: o mesmo instante da transição anterior é aceito.
    assertThat(
            envelopeSql(
                "concluding",
                "UPDATE public.envelope SET status = 'completed',"
                    + " status_changed_at = concluding_at, concluded_at = concluding_at"
                    + " WHERE id = ? AND ? IS NOT NULL"))
        .isEqualTo("ok");
  }

  @ParameterizedTest
  @ValueSource(strings = {"signed", "refused", "canceled"})
  void terminalSignerHasNoExit(String from) throws SQLException {
    for (String to : STATES.get("signer")) {
      if (to.equals(from)) {
        continue;
      }
      try (Connection api = database.connectAs("app_api")) {
        api.setAutoCommit(false);
        try {
          openAccount(api, TENANT);
          Ids ids = EnvelopeFixtures.insertAll(api, IDS, location, TENANT, START);
          Instant at = walkTo(api, "signer", ids, from, START).plusSeconds(1);
          assertThat(attempt(api, "signer", ids.signer(), to, at)).as(to).isEqualTo("EN001");
        } finally {
          api.rollback();
        }
      }
    }
  }

  @Test
  void signerInstantIsWrittenOnceAndOnlyWithTheTransition() throws SQLException {
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openAccount(api, TENANT);
        Ids ids = EnvelopeFixtures.insertAll(api, IDS, location, TENANT, START);
        assertThat(
                sqlState(
                    api,
                    "UPDATE public.signer SET viewed_at = ? WHERE id = ?",
                    START,
                    ids.signer()))
            .isEqualTo("EN002");
        walkTo(api, "signer", ids, "viewed", START);
        assertThat(
                sqlState(
                    api,
                    "UPDATE public.signer SET status = 'signed', signed_at = ?, viewed_at = ?"
                        + " WHERE id = ?",
                    START.plusSeconds(5),
                    START.plusSeconds(5),
                    ids.signer()))
            .isEqualTo("EN002");
      } finally {
        api.rollback();
      }
    }
  }

  @Test
  void rowsStartInTheInitialState() throws SQLException {
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openAccount(api, TENANT);
        Ids ids = EnvelopeFixtures.newIds(IDS, location);
        var file = EnvelopeFixtures.defaults("file", ids, TENANT, START);
        EnvelopeFixtures.insert(api, "file", file);
        var envelope = EnvelopeFixtures.defaults("envelope", ids, TENANT, START);
        // O instante terminal não está no grant de INSERT; o estado sozinho é recusado pelo
        // gatilho antes do CHECK.
        envelope.put("status", "canceled");
        assertThat(SchemaConstraintsIT.insertState(api, "envelope", envelope)).isEqualTo("EN001");
        EnvelopeFixtures.insert(
            api, "envelope", EnvelopeFixtures.defaults("envelope", ids, TENANT, START));
        var document = EnvelopeFixtures.defaults("document", ids, TENANT, START);
        document.put("status", "sealing");
        assertThat(SchemaConstraintsIT.insertState(api, "document", document)).isEqualTo("EN001");
        var signer = EnvelopeFixtures.defaults("signer", ids, TENANT, START);
        signer.put("status", "signed");
        assertThat(SchemaConstraintsIT.insertState(api, "signer", signer)).isEqualTo("EN001");
        EnvelopeFixtures.insert(
            api, "signer", EnvelopeFixtures.defaults("signer", ids, TENANT, START));
        var link = EnvelopeFixtures.defaults("signing_link", ids, TENANT, START);
        link.put("status", "read_only");
        assertThat(SchemaConstraintsIT.insertState(api, "signing_link", link)).isEqualTo("EN001");
      } finally {
        api.rollback();
      }
    }
  }

  /**
   * Pelo repositório, o instante do {@code Clock} é truncado no microssegundo, nunca arredondado:
   * {@code .123456999} grava {@code .123456}, e o relógio que não volta grava instantes que não
   * voltam.
   */
  @Test
  void repositoryTruncatesTheClockInstantToTheMicrosecond() throws SQLException {
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openAccount(api, TENANT);
        Ids ids = EnvelopeFixtures.insertAll(api, IDS, location, TENANT, START);
        EnvelopeRepository repository =
            new EnvelopeRepository(new SingleConnectionDataSource(api, true));
        Instant at = Instant.parse("2026-12-12T10:00:00.123456999Z");
        assertThat(
                repository.changeEnvelopeStatus(
                    ids.envelope(),
                    EnvelopeStatus.IN_PROGRESS,
                    EnvelopeStatus.CONCLUDING,
                    at,
                    null))
            .isTrue();
        assertThat(
                strings(
                    api,
                    "SELECT to_char(status_changed_at AT TIME ZONE 'UTC', 'HH24:MI:SS.US') || ' '"
                        + " || (concluding_at = status_changed_at) FROM public.envelope"
                        + " WHERE id = ?",
                    ids.envelope()))
            .containsExactly("10:00:00.123456 true");
        // O repositório confere o estado de origem: a mudança repetida não grava.
        assertThat(
                repository.changeEnvelopeStatus(
                    ids.envelope(),
                    EnvelopeStatus.IN_PROGRESS,
                    EnvelopeStatus.CONCLUDING,
                    at.plusSeconds(1),
                    null))
            .isFalse();
      } finally {
        api.rollback();
      }
    }
  }

  // Concorrência

  /**
   * Por rodada, 16 transações do {@code app_api} tentam, sobre o mesmo envelope em {@code
   * in_progress}, 8 delas {@code canceled} e 8 {@code concluding}, cada uma gravando os dois
   * instantes (o próprio e o outro nulo), sem conferir o estado no {@code WHERE}. 200 rodadas com
   * envelopes novos, três execuções. Em cada rodada, exatamente uma transação grava, o estado lido
   * depois é o dela, com o instante dela e o outro nulo.
   */
  @Test
  void concurrentCancelAndConclusionLeaveExactlyOneWinner() throws Exception {
    Map<String, Integer> totals = new LinkedHashMap<>();
    for (int run = 1; run <= RUNS; run++) {
      List<UUID> envelopes = new ArrayList<>();
      try (Connection api = database.connectAs("app_api")) {
        api.setAutoCommit(false);
        openAccount(api, TENANT);
        for (int round = 0; round < ROUNDS; round++) {
          envelopes.add(EnvelopeFixtures.insertAll(api, IDS, location, TENANT, START).envelope());
        }
        api.commit();
      }
      List<Connection> connections = new ArrayList<>();
      for (int i = 0; i < THREADS; i++) {
        Connection connection = database.connectAs("app_api");
        connection.setAutoCommit(false);
        connections.add(connection);
      }
      ExecutorService executor = Executors.newFixedThreadPool(THREADS);
      try {
        for (UUID envelope : envelopes) {
          CyclicBarrier barrier = new CyclicBarrier(THREADS);
          List<Future<String>> results = new ArrayList<>();
          for (int i = 0; i < THREADS; i++) {
            Connection connection = connections.get(i);
            String target = i % 2 == 0 ? "canceled" : "concluding";
            Instant at = START.plusSeconds(1).plusNanos(1000L * i);
            results.add(executor.submit(() -> race(connection, barrier, envelope, target, at)));
          }
          List<String> winners = new ArrayList<>();
          for (Future<String> result : results) {
            String outcome = result.get(60, TimeUnit.SECONDS);
            totals.merge(outcome.startsWith("won") ? "won" : outcome, 1, Integer::sum);
            if (outcome.startsWith("won")) {
              winners.add(outcome);
            }
          }
          assertThat(winners).as("vencedores da rodada").hasSize(1);
          String winner = winners.getFirst().substring(4);
          try (Connection admin = database.admin()) {
            assertThat(
                    strings(
                        admin,
                        "SELECT status || ' ' || (concluding_at IS NOT NULL) || ' '"
                            + " || (canceled_at IS NOT NULL) || ' '"
                            + " || (coalesce(concluding_at, canceled_at) = status_changed_at)"
                            + " FROM public.envelope WHERE id = ?",
                        envelope))
                .containsExactly(
                    winner.equals("canceled")
                        ? "canceled false true true"
                        : "concluding true false true");
          }
        }
      } finally {
        executor.shutdownNow();
        for (Connection connection : connections) {
          connection.close();
        }
      }
    }
    try (Connection admin = database.admin()) {
      assertThat(
              strings(
                  admin,
                  "SELECT count(*)::text FROM public.envelope"
                      + " WHERE concluding_at IS NOT NULL AND canceled_at IS NOT NULL"))
          .containsExactly("0");
    }
    // Volume e resultado registrados no relatório do teste.
    System.out.println(
        "concurrency: runs=" + RUNS + " rounds=" + ROUNDS + " threads=" + THREADS + " " + totals);
    assertThat(totals.get("won")).isEqualTo(RUNS * ROUNDS);
  }

  private static String race(
      Connection connection, CyclicBarrier barrier, UUID envelope, String target, Instant at)
      throws Exception {
    try {
      openAccount(connection, TENANT);
      barrier.await(30, TimeUnit.SECONDS);
      int changed =
          update(
              connection,
              "UPDATE public.envelope SET status = ?, status_changed_at = ?, concluding_at = ?,"
                  + " canceled_at = ? WHERE id = ?",
              target,
              at,
              target.equals("concluding") ? at : null,
              target.equals("canceled") ? at : null,
              envelope);
      connection.commit();
      return changed == 1 ? "won " + target : "rows " + changed;
    } catch (SQLException e) {
      connection.rollback();
      return e.getSQLState();
    }
  }

  // Apoio

  private static String envelopeAttempt(String from, String to) throws SQLException {
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openAccount(api, TENANT);
        Ids ids = EnvelopeFixtures.insertAll(api, IDS, location, TENANT, START);
        Instant at = walkTo(api, "envelope", ids, from, START).plusSeconds(1);
        return attempt(api, "envelope", ids.envelope(), to, at);
      } finally {
        api.rollback();
      }
    }
  }

  /**
   * Leva um envelope ao estado e roda o {@code UPDATE}; os parâmetros são o instante seguinte,
   * repetido quantas vezes o comando pedir antes do id, e o id por último.
   */
  private static String envelopeSql(String from, String sql) throws SQLException {
    try (Connection api = database.connectAs("app_api")) {
      api.setAutoCommit(false);
      try {
        openAccount(api, TENANT);
        Ids ids = EnvelopeFixtures.insertAll(api, IDS, location, TENANT, START);
        Instant at = walkTo(api, "envelope", ids, from, START).plusSeconds(1);
        int placeholders = (int) sql.chars().filter(c -> c == '?').count();
        Object[] parameters = new Object[placeholders];
        int idIndex = sql.indexOf("id = ?") < 0 ? -1 : countBefore(sql, sql.indexOf("id = ?"));
        for (int i = 0; i < placeholders; i++) {
          parameters[i] = i == idIndex ? ids.envelope() : at;
        }
        String before = snapshot(api, "envelope", ids.envelope());
        String result = sqlState(api, sql, parameters);
        if (!result.equals("ok")) {
          assertThat(snapshot(api, "envelope", ids.envelope())).isEqualTo(before);
        }
        return result;
      } finally {
        api.rollback();
      }
    }
  }

  private static int countBefore(String sql, int position) {
    return (int) sql.substring(0, position).chars().filter(c -> c == '?').count();
  }

  private static String sqlState(Connection connection, String sql, Object... parameters)
      throws SQLException {
    var savepoint = connection.setSavepoint();
    try {
      int changed = update(connection, sql, parameters);
      return changed == 1 ? "ok" : "rows " + changed;
    } catch (SQLException e) {
      connection.rollback(savepoint);
      return e.getSQLState();
    }
  }
}
