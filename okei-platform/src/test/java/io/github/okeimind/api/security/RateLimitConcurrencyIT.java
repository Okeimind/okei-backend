package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.internal.ratelimit.KeyCoalescer;
import io.github.okeimind.api.internal.ratelimit.LimiterDataSource;
import io.github.okeimind.api.ratelimit.CredentialRateLimiter;
import io.github.okeimind.api.ratelimit.RateLimitHeaders;
import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TestEnvironments;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Rajada concorrente e disputa da linha do balde, com o cliente HTTP real, o pool do negócio com 10
 * conexões, o pool do limitador no padrão (4 conexões, {@code lock_timeout} de 100 ms, {@code
 * statement_timeout} de 150 ms), o prazo de produção de 200 ms, o Tomcat com 200 threads e o
 * relógio simulado parado.
 *
 * <ol>
 *   <li>200 requisições simultâneas da mesma credencial, em três rodadas, dão no máximo 100
 *       aprovadas, e as outras recebem 429 com {@code Retry-After}, sem 500; o esperado, exatamente
 *       100 e nenhuma disputa, indisponibilidade ou saturação, também é conferido.
 *   <li>Com a linha da credencial travada por outra transação (pelo menos 2 s), 200 simultâneas dão
 *       no máximo 100 aprovadas, pelo balde local, sem 500; com a trava de pé, nenhuma conexão do
 *       limitador espera a trava mais que o {@code lock_timeout} com a margem de {@value
 *       #LOCK_MARGIN_MS} ms, nenhuma conexão fora do pool do limitador espera a linha, e o executor
 *       não passa de 4 threads, nem com uma rajada espalhada por outras dez credenciais ao mesmo
 *       tempo.
 *   <li>Durante a mesma trava, 10 requisições de outra credencial são decididas pelo balde global,
 *       sem falha registrada, cada uma em menos de {@value #VICTIM_LIMIT_MS} ms.
 *   <li>Com a tabela renomeada, e depois com o privilégio retirado, as 100 primeiras passam pelo
 *       balde local e a 101ª recebe 429, sem 500, com o sinal {@code ratelimit_store_unavailable} e
 *       a métrica.
 *   <li>Com o comando da chave segurado pelo teste, a requisição que seria a 101ª do grupo recebe
 *       429 na hora, sem esperar o comando ({@link HeldCommand}).
 *   <li>Cinco travas da linha com uma requisição decidida pelo balde global entre elas não devolvem
 *       ao balde local as fichas que ele já gastou.
 *   <li>Com o teto de chaves locais ocupado por credenciais que já voltaram a encher, a credencial
 *       nova tem o seu balde local quando a tabela some ({@link SmallLocalMap}).
 * </ol>
 *
 * Os valores medidos saem na saída padrão, com o prefixo {@code RATE_LIMIT_CONCURRENCY}.
 */
@ApiRole
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
@Import(ApiTestConfiguration.class)
class RateLimitConcurrencyIT {

  /** Margem sobre o {@code lock_timeout} de 100 ms para a espera de uma conexão do limitador. */
  static final long LOCK_MARGIN_MS = 400;

  /** Limite de latência de cada requisição da vítima durante a trava do atacante. */
  static final long VICTIM_LIMIT_MS = 500;

  private static final int BURST = 100;
  private static final int CONCURRENT = 200;
  private static final int POOL = 4;
  private static final String BAITS = "/v1/test/baits";

  @LocalServerPort int port;

  @Autowired MeterRegistry meters;

  @Autowired CredentialRateLimiter limiter;

  @Autowired MutableClock clock;

  ApiHttp http;
  ApiTestDatabase db;
  ApiFixtures f;
  ExecutorService callers;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    ApiTestDatabase.register(registry, 10, 200);
  }

  @BeforeEach
  void setUp() {
    http = new ApiHttp(port);
    db = ApiTestDatabase.get();
    f = db.fixtures();
    freshBuckets();
    callers = Executors.newFixedThreadPool(CONCURRENT + 20);
  }

  @AfterEach
  void tearDown() {
    callers.shutdownNow();
  }

  /** (1) Rajada de 200 da mesma credencial, três rodadas. */
  @Test
  void burstOfTwoHundredApprovesAtMostTheBurst() throws Exception {
    for (int round = 0; round < 3; round++) {
      freshBuckets();
      double[] before = failures();

      List<HttpResponse<String>> responses = burst(bearer(f.x1Key), CONCURRENT);

      Counts counts = Counts.of(responses);
      double[] after = failures();
      System.out.printf(
          "RATE_LIMIT_CONCURRENCY burst round=%d approved=%d limited=%d other=%d"
              + " contended=%.0f unavailable=%.0f saturated=%.0f%n",
          round,
          counts.approved,
          counts.limited,
          counts.other,
          after[0] - before[0],
          after[1] - before[1],
          after[2] - before[2]);
      assertThat(counts.approved).as("round %d", round).isLessThanOrEqualTo(BURST);
      assertThat(counts.other).as("round %d", round).isZero();
      assertEvery429HasRetryAfter(responses);
      assertThat(counts.approved).as("round %d", round).isEqualTo(BURST);
      assertThat(after).as("round %d", round).containsExactly(before);
    }
  }

  /**
   * O banco para por mais que o prazo entre duas rodadas, como numa máquina parada: a rodada
   * seguinte cai inteira no balde local, que voltou cheio com o relógio, e aprova até a rajada.
   */
  @Test
  void roundAfterAPauseOfTheStoreApprovesUpToTheBurstAndNeverZero() throws Exception {
    freshBuckets();
    assertThat(Counts.of(burst(bearer(f.x1Key), CONCURRENT)).approved).isPositive();

    freshBuckets();
    List<HttpResponse<String>> responses;
    try (Connection pause = db.admin();
        Statement statement = pause.createStatement()) {
      pause.setAutoCommit(false);
      statement.execute("LOCK TABLE public.rate_limit_bucket IN ACCESS EXCLUSIVE MODE");
      long pausedAt = System.nanoTime();
      try {
        responses = burst(bearer(f.x1Key), CONCURRENT);
        while (System.nanoTime() - pausedAt < Duration.ofMillis(300).toNanos()) {
          Thread.onSpinWait();
        }
      } finally {
        pause.rollback();
      }
    }

    Counts counts = Counts.of(responses);
    assertThat(counts.approved).isPositive().isLessThanOrEqualTo(BURST);
    assertThat(counts.other).isZero();
    assertEvery429HasRetryAfter(responses);
  }

  /** Baldes globais e locais cheios: sem o avanço, a rodada herdaria o balde local gasto. */
  private void freshBuckets() {
    db.clearRateLimitBuckets();
    clock.advance(Duration.ofMinutes(1));
  }

  /** (2) e (3) Linha travada por outra transação, e uma vítima de outra credencial. */
  @Test
  void lockedRowIsDecidedLocallyWithoutHoldingConnectionsOrHurtingOthers() throws Exception {
    assertThat(http.get(BAITS, bearer(f.x2Key)).headers().firstValue(RateLimitHeaders.REMAINING))
        .contains("99");
    KeyCoalescer coalescer = coalescer();
    long maxWaitMs = 0;
    List<String> outsiders = new ArrayList<>();
    int maxThreads = 0;
    List<HttpResponse<String>> attack;
    List<Long> victimMs = new ArrayList<>();
    List<HttpResponse<String>> victim = new ArrayList<>();
    double[] beforeVictim;
    double[] afterVictim;
    double contendedBefore = failures()[0];
    List<HttpResponse<String>> spreadResponses = new ArrayList<>();
    try (Connection lock = db.admin();
        Connection watch = db.admin()) {
      lock.setAutoCommit(false);
      long lockedAt = System.nanoTime();
      try (Statement statement = lock.createStatement()) {
        statement.executeQuery("SELECT * FROM public.rate_limit_bucket FOR UPDATE").close();

        List<Future<HttpResponse<String>>> pending = start(bearer(f.x2Key), CONCURRENT);
        while (pending.stream().anyMatch(each -> !each.isDone())) {
          for (LockWait wait : lockWaits(watch)) {
            if (wait.limiter) {
              maxWaitMs = Math.max(maxWaitMs, wait.waitMs);
            } else {
              outsiders.add(wait.applicationName);
            }
          }
          maxThreads = Math.max(maxThreads, coalescer.threads());
          Thread.onSpinWait();
        }
        attack = collect(pending);
        maxThreads = Math.max(maxThreads, coalescer.threads());

        beforeVictim = failures();
        for (int i = 0; i < 10; i++) {
          long started = System.nanoTime();
          victim.add(http.get(BAITS, bearer(f.y1Key)));
          victimMs.add(Duration.ofNanos(System.nanoTime() - started).toMillis());
        }
        afterVictim = failures();

        // Várias chaves ao mesmo tempo, com a trava de pé: o executor não passa das vagas.
        List<Future<HttpResponse<String>>> spread = startSpread(CONCURRENT);
        while (spread.stream().anyMatch(each -> !each.isDone())) {
          maxThreads = Math.max(maxThreads, coalescer.threads());
          Thread.onSpinWait();
        }
        spreadResponses.addAll(collect(spread));
        assertThat(Duration.ofNanos(System.nanoTime() - lockedAt))
            .as("the lock is still held")
            .isLessThan(Duration.ofSeconds(60));
        while (Duration.ofNanos(System.nanoTime() - lockedAt).compareTo(Duration.ofSeconds(2))
            < 0) {
          for (LockWait wait : lockWaits(watch)) {
            if (wait.limiter) {
              maxWaitMs = Math.max(maxWaitMs, wait.waitMs);
            } else {
              outsiders.add(wait.applicationName);
            }
          }
          Thread.onSpinWait();
        }
      } finally {
        lock.rollback();
      }
    }

    Counts counts = Counts.of(attack);
    System.out.printf(
        "RATE_LIMIT_CONCURRENCY locked approved=%d limited=%d other=%d contended=%.0f"
            + " maxLockWaitMs=%d maxThreads=%d victimMs=%s%n",
        counts.approved,
        counts.limited,
        counts.other,
        failures()[0] - contendedBefore,
        maxWaitMs,
        maxThreads,
        victimMs);
    assertThat(counts.approved).isLessThanOrEqualTo(BURST);
    assertThat(counts.other).isZero();
    assertEvery429HasRetryAfter(attack);
    assertThat(failures()[0] - contendedBefore).isPositive();
    assertThat(maxWaitMs).isLessThanOrEqualTo(100 + LOCK_MARGIN_MS);
    assertThat(outsiders).isEmpty();
    assertThat(maxThreads).isLessThanOrEqualTo(POOL);
    assertThat(spreadResponses).noneMatch(response -> response.statusCode() >= 500);

    for (int i = 0; i < victim.size(); i++) {
      assertThat(victim.get(i).statusCode()).isEqualTo(200);
      assertThat(victim.get(i).headers().firstValue(RateLimitHeaders.REMAINING))
          .contains(Integer.toString(BURST - 1 - i));
    }
    assertThat(afterVictim).containsExactly(beforeVictim);
    assertThat(victimMs).allSatisfy(ms -> assertThat(ms).isLessThan(VICTIM_LIMIT_MS));
  }

  /** (4) Tabela renomeada: balde local cheio para a credencial que a instância não viu. */
  @Test
  void renamedTableIsDecidedByTheLocalBucket() throws Exception {
    storeDownBurst(
        f.z1Key,
        "ALTER TABLE public.rate_limit_bucket RENAME TO rate_limit_bucket_away",
        "ALTER TABLE public.rate_limit_bucket_away RENAME TO rate_limit_bucket");
  }

  /** (4) Privilégio retirado do {@code app_api}: balde local, como na tabela ausente. */
  @Test
  void revokedPrivilegeIsDecidedByTheLocalBucket() throws Exception {
    storeDownBurst(
        f.z2SandboxKey,
        "REVOKE ALL ON public.rate_limit_bucket FROM app_api",
        "GRANT SELECT, INSERT, UPDATE, DELETE ON public.rate_limit_bucket TO app_api");
  }

  /** (6) Travas alternadas com {@code ok}: o balde local gasta a rajada uma vez só. */
  @Test
  void repeatedLocksDoNotRefillTheLocalBucket() throws Exception {
    List<Integer> global = new ArrayList<>();
    List<Integer> local = new ArrayList<>();
    try (Connection lock = db.admin();
        Connection watch = db.admin();
        Statement statement = lock.createStatement()) {
      lock.setAutoCommit(false);
      for (int cycle = 0; cycle < 5; cycle++) {
        double[] before = failures();
        global.add(http.get(BAITS, bearer(f.y1Key)).statusCode());
        assertThat(failures()).as("cycle %d decided by the store", cycle).containsExactly(before);
        try {
          statement.executeQuery("SELECT * FROM public.rate_limit_bucket FOR UPDATE").close();
          List<HttpResponse<String>> responses = burst(bearer(f.y1Key), CONCURRENT);
          Counts counts = Counts.of(responses);
          local.add(counts.approved);
          assertThat(counts.other).as("cycle %d", cycle).isZero();
          assertEvery429HasRetryAfter(responses);
          // O último comando sai pelo lock_timeout antes de a trava cair, sem gastar ficha.
          long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
          while (!lockWaits(watch).isEmpty() && System.nanoTime() < until) {
            Thread.onSpinWait();
          }
          assertThat(lockWaits(watch)).isEmpty();
        } finally {
          lock.rollback();
        }
      }
    }

    System.out.printf("RATE_LIMIT_CONCURRENCY repeated_locks global=%s local=%s%n", global, local);
    assertThat(global).containsOnly(200);
    assertThat(local).containsExactly(BURST - 1, 0, 0, 0, 0);
  }

  private void storeDownBurst(Credential credential, String breakIt, String fixIt)
      throws Exception {
    double before = failures()[1];
    List<HttpResponse<String>> responses = new ArrayList<>();
    List<String> lines;
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement();
        CapturedLogs captured = CapturedLogs.start()) {
      statement.execute(breakIt);
      try {
        for (int i = 0; i <= BURST; i++) {
          responses.add(http.get(BAITS, bearer(credential)));
        }
      } finally {
        statement.execute(fixIt);
      }
      lines = captured.lines();
    }

    for (int i = 0; i < BURST; i++) {
      assertThat(responses.get(i).statusCode()).as("request %d", i + 1).isEqualTo(200);
      assertThat(responses.get(i).headers().firstValue(RateLimitHeaders.REMAINING))
          .contains(Integer.toString(BURST - 1 - i));
    }
    assertThat(responses.get(BURST).statusCode()).isEqualTo(429);
    assertThat(responses.get(BURST).headers().firstValue("Retry-After")).contains("1");
    assertThat(failures()[1] - before).isEqualTo(BURST + 1);
    assertThat(lines)
        .filteredOn(line -> line.contains("ratelimit_store_unavailable bucket=credential"))
        .hasSize(BURST + 1);
  }

  // Apoio

  /** O coalescedor que o limitador montado usa, lido só pelo teste. */
  private static KeyCoalescer coalescerOf(CredentialRateLimiter limiter) {
    Object buckets = ReflectionTestUtils.getField(limiter, "buckets");
    Object store = ReflectionTestUtils.getField(buckets, "store");
    return (KeyCoalescer) ReflectionTestUtils.getField(store, "coalescer");
  }

  private KeyCoalescer coalescer() {
    return coalescerOf(limiter);
  }

  /** Contadores de {@code contended}, {@code unavailable} e {@code saturated}. */
  private double[] failures() {
    return new double[] {failure("contended"), failure("unavailable"), failure("saturated")};
  }

  private double failure(String result) {
    return meters
        .find("okei.ratelimit.store_failure")
        .tags("bucket", "credential", "result", result)
        .counters()
        .stream()
        .mapToDouble(counter -> counter.count())
        .sum();
  }

  private List<HttpResponse<String>> burst(String authorization, int count) throws Exception {
    return collect(start(authorization, count));
  }

  private List<Future<HttpResponse<String>>> start(String authorization, int count) {
    CyclicBarrier barrier = new CyclicBarrier(count);
    List<Future<HttpResponse<String>>> pending = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      pending.add(
          callers.submit(() -> {
            barrier.await(30, TimeUnit.SECONDS);
            return http.get(BAITS, authorization);
          }));
    }
    return pending;
  }

  /**
   * Rajada espalhada por várias credenciais, cada uma com a rota que ela aceita. Fora a da trava e
   * as do armazenamento fora, que precisam chegar sem saldo visto.
   */
  private List<Future<HttpResponse<String>>> startSpread(int count) {
    List<Credential> spread =
        List.of(
            f.x1Key,
            f.x1ReadOnly,
            f.x3SandboxKey,
            f.xOffKey,
            f.xOrgKey,
            f.xOrgSandboxKey,
            f.yOrgKey,
            f.zOrgKey,
            f.zOrgSandboxKey,
            f.y1Key);
    CyclicBarrier barrier = new CyclicBarrier(count);
    List<Future<HttpResponse<String>>> pending = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      Credential credential = spread.get(i % spread.size());
      String path = credential.accountId() == null ? "/v1/test/organization/baits" : BAITS;
      pending.add(
          callers.submit(() -> {
            barrier.await(30, TimeUnit.SECONDS);
            return http.get(path, bearer(credential));
          }));
    }
    return pending;
  }

  private static List<HttpResponse<String>> collect(List<Future<HttpResponse<String>>> pending)
      throws Exception {
    List<HttpResponse<String>> responses = new ArrayList<>();
    for (Future<HttpResponse<String>> each : pending) {
      responses.add(each.get(60, TimeUnit.SECONDS));
    }
    return responses;
  }

  private static void assertEvery429HasRetryAfter(List<HttpResponse<String>> responses) {
    assertThat(responses)
        .filteredOn(response -> response.statusCode() == 429)
        .allSatisfy(response -> {
          assertThat(response.headers().firstValue("Retry-After")).isPresent();
          assertThat(response.headers().firstValue(RateLimitHeaders.REMAINING)).contains("0");
        });
  }

  /** Conexões do {@code app_api} esperando uma trava na tabela dos baldes. */
  private static List<LockWait> lockWaits(Connection admin) throws Exception {
    List<LockWait> waits = new ArrayList<>();
    try (Statement statement = admin.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT application_name,"
                    + " (EXTRACT(EPOCH FROM clock_timestamp() - query_start) * 1000)::bigint"
                    + " FROM pg_stat_activity WHERE usename = 'app_api'"
                    + " AND wait_event_type = 'Lock'"
                    + " AND position('rate_limit_bucket' in query) > 0")) {
      while (rows.next()) {
        String name = rows.getString(1);
        waits.add(
            new LockWait(name, LimiterDataSource.APPLICATION_NAME.equals(name), rows.getLong(2)));
      }
    }
    return waits;
  }

  private record LockWait(String applicationName, boolean limiter, long waitMs) {}

  private record Counts(int approved, int limited, int other) {
    static Counts of(List<HttpResponse<String>> responses) {
      Predicate<HttpResponse<String>> ok = response -> response.statusCode() == 200;
      Predicate<HttpResponse<String>> limited = response -> response.statusCode() == 429;
      int approved = (int) responses.stream().filter(ok).count();
      int refused = (int) responses.stream().filter(limited).count();
      return new Counts(approved, refused, responses.size() - approved - refused);
    }
  }

  /**
   * (5) Grupo cheio. Para segurar o comando da chave enquanto o grupo enche, este contexto sobe com
   * {@code lock_timeout} de 5 s, {@code statement_timeout} de 6 s e prazo de 5 s: com os valores de
   * produção, o comando preso numa trava sai em 100 ms, antes de o teste juntar as 100 requisições
   * do grupo. A trava da linha é a do teste.
   */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @ApiRole
  @SpringBootTest(
      webEnvironment = WebEnvironment.RANDOM_PORT,
      properties = {
        TestEnvironments.OUTSIDE_LOCAL_MODE,
        "okei.api.rate-limit.lock-timeout=5s",
        "okei.api.rate-limit.statement-timeout=6s",
        "okei.api.rate-limit.store-timeout=5s"
      })
  @Import(ApiTestConfiguration.class)
  class HeldCommand {

    @LocalServerPort int heldPort;

    @Autowired MeterRegistry heldMeters;

    @Autowired CredentialRateLimiter heldLimiter;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
      ApiTestDatabase.register(registry, 10, 200);
    }

    @Test
    void requestBeyondTheGroupIsRefusedAtOnceWithoutWaitingForTheCommand() throws Exception {
      ApiHttp client = new ApiHttp(heldPort);
      ApiTestDatabase database = ApiTestDatabase.get();
      database.clearRateLimitBuckets();
      String key = bearer(database.fixtures().x1Key);
      assertThat(client.get(BAITS, key).statusCode()).isEqualTo(200);
      KeyCoalescer coalescer = coalescerOf(heldLimiter);
      double queueFull = queueFull();
      ExecutorService group = Executors.newFixedThreadPool(BURST + 1);
      List<CompletableFuture<HttpResponse<String>>> pending = new ArrayList<>();
      HttpResponse<String> overflow;
      long overflowMs;
      try (Connection lock = database.admin();
          Connection watch = database.admin()) {
        lock.setAutoCommit(false);
        try (Statement statement = lock.createStatement()) {
          statement.executeQuery("SELECT * FROM public.rate_limit_bucket FOR UPDATE").close();
          pending.add(CompletableFuture.supplyAsync(() -> client.get(BAITS, key), group));
          long until = System.nanoTime() + Duration.ofSeconds(4).toNanos();
          while (lockWaits(watch).isEmpty() && System.nanoTime() < until) {
            Thread.onSpinWait();
          }
          assertThat(lockWaits(watch)).isNotEmpty();
          for (int i = 0; i < BURST; i++) {
            pending.add(CompletableFuture.supplyAsync(() -> client.get(BAITS, key), group));
          }
          while (coalescer.waiting() < BURST && System.nanoTime() < until) {
            Thread.onSpinWait();
          }
          assertThat(coalescer.waiting()).isEqualTo(BURST);

          long started = System.nanoTime();
          overflow = client.get(BAITS, key);
          overflowMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
          assertThat(pending).noneMatch(CompletableFuture::isDone);
        } finally {
          lock.rollback();
        }
      } finally {
        List<HttpResponse<String>> released = new ArrayList<>();
        for (CompletableFuture<HttpResponse<String>> each : pending) {
          released.add(each.get(60, TimeUnit.SECONDS));
        }
        group.shutdownNow();
        assertThat(released).noneMatch(response -> response.statusCode() >= 500);
      }

      System.out.printf("RATE_LIMIT_CONCURRENCY queue_full overflowMs=%d%n", overflowMs);
      assertThat(overflow.statusCode()).isEqualTo(429);
      assertThat(overflow.headers().firstValue("Retry-After")).contains("1");
      assertThat(overflow.headers().firstValue(RateLimitHeaders.REMAINING)).contains("0");
      assertThat(queueFull() - queueFull).isEqualTo(1);
    }

    private double queueFull() {
      return heldMeters
          .find("okei.ratelimit.decision")
          .tags("bucket", "credential", "result", "queue_full")
          .counters()
          .stream()
          .mapToDouble(counter -> counter.count())
          .sum();
    }
  }

  /**
   * (7) Teto local de 5 chaves, ocupado por cinco credenciais que o balde global decidiu. Uma hora
   * depois a tabela some, e a sexta credencial precisa de um balde local.
   */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @ApiRole
  @SpringBootTest(
      webEnvironment = WebEnvironment.RANDOM_PORT,
      properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, "okei.api.rate-limit.local-max-keys=5"})
  @Import(ApiTestConfiguration.class)
  class SmallLocalMap {

    @LocalServerPort int smallPort;

    @Autowired MutableClock smallClock;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
      ApiTestDatabase.register(registry, 10, 200);
    }

    @Test
    void refilledCredentialsMakeRoomForANewOneWhenTheStoreIsDown() throws Exception {
      ApiHttp client = new ApiHttp(smallPort);
      ApiTestDatabase database = ApiTestDatabase.get();
      ApiFixtures fixtures = database.fixtures();
      database.clearRateLimitBuckets();
      for (Credential each :
          List.of(
              fixtures.x1Key,
              fixtures.x2Key,
              fixtures.z1Key,
              fixtures.x3SandboxKey,
              fixtures.z2SandboxKey)) {
        assertThat(client.get(BAITS, bearer(each)).statusCode()).isEqualTo(200);
      }
      smallClock.advance(Duration.ofHours(1));

      List<HttpResponse<String>> responses = new ArrayList<>();
      try (Connection admin = database.admin();
          Statement statement = admin.createStatement()) {
        statement.execute("ALTER TABLE public.rate_limit_bucket RENAME TO rate_limit_bucket_away");
        try {
          for (int i = 0; i < 150; i++) {
            responses.add(client.get(BAITS, bearer(fixtures.y1Key)));
          }
        } finally {
          statement.execute(
              "ALTER TABLE public.rate_limit_bucket_away RENAME TO rate_limit_bucket");
        }
      }

      Counts counts = Counts.of(responses);
      assertThat(counts.approved).isEqualTo(BURST);
      assertThat(counts.limited).isEqualTo(50);
      assertThat(responses)
          .allSatisfy(response ->
              assertThat(response.headers().firstValue(RateLimitHeaders.REMAINING)).isPresent());
    }
  }
}
