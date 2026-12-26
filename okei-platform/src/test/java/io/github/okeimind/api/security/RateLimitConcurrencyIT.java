package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.HmacKeys;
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
import java.time.Instant;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;

/**
 * Rajada concorrente e disputa da linha do balde, com o cliente HTTP real, o pool do negócio com 10
 * conexões, o pool do limitador com até 4, o Tomcat com 200 threads e o relógio simulado parado.
 *
 * <p>Com os prazos de produção ({@code lock_timeout} de 100 ms, {@code statement_timeout} de 150 ms
 * e 200 ms por requisição), o banco lento leva a decisão ao balde local. Aqui só entra o que vale
 * com qualquer carga da máquina, e o atraso do banco é provocado pelo teste:
 *
 * <ol>
 *   <li>Com o banco atrasado e depois são, uma credencial tem no máximo (K + 1) × 100 aprovadas,
 *       com K instâncias decidindo pelo balde local, sem 500 e com {@code Retry-After} em todo 429.
 *   <li>A rodada que cai inteira no balde local, depois de uma pausa do banco, aprova até 100.
 *   <li>Com a tabela renomeada, e depois com o privilégio retirado, as 100 primeiras passam pelo
 *       balde local e a 101ª recebe 429, sem 500, com o sinal {@code ratelimit_store_unavailable} e
 *       a métrica.
 *   <li>Com o teto de chaves locais ocupado por credenciais que já voltaram a encher, a credencial
 *       nova tem o seu balde local quando a tabela some ({@link SmallLocalMap}).
 * </ol>
 *
 * <p>As contas exatas rodam com prazo folgado, em que o banco são sempre decide:
 *
 * <ol>
 *   <li>200 requisições simultâneas da mesma credencial, numa instância ou divididas entre duas,
 *       dão exatamente 100 aprovadas, em três rodadas, sem disputa, indisponibilidade ou saturação.
 *   <li>Linha travada, vítima de outra credencial, travas repetidas e grupo cheio, em {@link
 *       AmpleDeadline}.
 * </ol>
 *
 * Os valores medidos saem na saída padrão, com o prefixo {@code RATE_LIMIT_CONCURRENCY}.
 */
@ApiRole
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import(ApiTestConfiguration.class)
class RateLimitConcurrencyIT {

  /** Nenhum comando do limitador vence por tempo: só o banco decide. */
  private static final String[] NO_DEADLINE = {
    "okei.api.rate-limit.lock-timeout=30s",
    "okei.api.rate-limit.statement-timeout=30s",
    "okei.api.rate-limit.socket-timeout=60s",
    "okei.api.rate-limit.store-timeout=30s"
  };

  private static final int BURST = 100;
  private static final int CONCURRENT = 200;
  private static final int POOL = 4;
  private static final String BAITS = "/v1/test/baits";

  @LocalServerPort int port;

  @Autowired MeterRegistry meters;

  @Autowired CredentialRateLimiter limiter;

  @Autowired MutableClock clock;

  @Autowired Environment environment;

  ApiInstance api;
  ApiTestDatabase db;
  ApiFixtures f;
  ExecutorService callers;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    ApiTestDatabase.register(registry, 10, 200);
  }

  @BeforeEach
  void setUp() {
    api = new ApiInstance(port, limiter, meters, clock);
    db = ApiTestDatabase.get();
    f = db.fixtures();
    freshBuckets(api);
    callers = Executors.newFixedThreadPool(CONCURRENT + 20);
  }

  @AfterEach
  void tearDown() {
    callers.shutdownNow();
  }

  /**
   * O limite do modo degradado, com uma e com duas instâncias: o banco atrasa, os baldes locais
   * decidem, e depois ele volta e ainda aprova a capacidade dele. O atraso de 300 ms passa do
   * {@code statement_timeout}, e nada chega à tabela; com o de 120 ms, o comando grava depois de
   * vencido o prazo da requisição. O relógio parado não repõe ficha.
   */
  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  void degradedModeApprovesAtMostOneBurstPerInstancePlusTheGlobalOne(int count) throws Exception {
    List<ApiInstance> instances = new ArrayList<>(List.of(api));
    try {
      while (instances.size() < count) {
        instances.add(ApiInstance.start(bucketKey()));
      }
      for (int delayMs : List.of(300, 120)) {
        freshBuckets(instances);
        List<double[]> before = instances.stream().map(ApiInstance::failures).toList();
        List<HttpResponse<String>> responses = new ArrayList<>();
        try (Connection admin = db.admin()) {
          onBucketWrite(admin, "PERFORM pg_sleep(" + delayMs / 1000.0 + ")");
          try {
            for (int wave = 0; wave < 3; wave++) {
              responses.addAll(burst(instances, bearer(f.x1Key), BURST * count));
            }
          } finally {
            dropOnBucketWrite(admin);
          }
        }
        int duringTheDelay = Counts.of(responses).approved;
        for (int wave = 0; wave < 2; wave++) {
          responses.addAll(burst(instances, bearer(f.x1Key), BURST * count));
        }

        Counts counts = Counts.of(responses);
        System.out.printf(
            "RATE_LIMIT_CONCURRENCY degraded instances=%d delayMs=%d approved=%d duringTheDelay=%d"
                + " limited=%d other=%d%n",
            count, delayMs, counts.approved, duringTheDelay, counts.limited, counts.other);
        assertThat(counts.approved)
            .as("delay of %d ms", delayMs)
            .isLessThanOrEqualTo((count + 1) * BURST);
        assertThat(counts.other).as("delay of %d ms", delayMs).isZero();
        assertEvery429HasRetryAfter(responses);
        if (delayMs == 300) {
          for (int i = 0; i < count; i++) {
            assertThat(instances.get(i).failures()[1])
                .as("instance %d decided locally", i)
                .isGreaterThan(before.get(i)[1]);
          }
        }
      }
    } finally {
      for (ApiInstance started : instances.subList(1, instances.size())) {
        started.close();
      }
    }
  }

  /**
   * Com o banco são, a rajada de 200 da mesma credencial aprova exatamente a capacidade, numa
   * instância só e dividida entre duas. As duas sobem sem prazo que vença: com os de produção, a
   * máquina cheia levaria a decisão ao balde local.
   */
  @Test
  void healthyStoreApprovesExactlyTheBurstInOneInstanceAndAcrossTwo() throws Exception {
    try (ApiInstance first = ApiInstance.start(bucketKey(), NO_DEADLINE);
        ApiInstance second = ApiInstance.start(bucketKey(), NO_DEADLINE)) {
      List<ApiInstance> both = List.of(first, second);
      both.forEach(each -> each.warmUp(BAITS, bearer(f.x2Key)));
      for (List<ApiInstance> instances : List.of(List.of(first), both)) {
        for (int round = 0; round < 3; round++) {
          freshBuckets(both);
          double[] firstBefore = first.failures();
          double[] secondBefore = second.failures();

          List<HttpResponse<String>> responses = burst(instances, bearer(f.x1Key), CONCURRENT);

          Counts counts = Counts.of(responses);
          System.out.printf(
              "RATE_LIMIT_CONCURRENCY burst instances=%d round=%d approved=%d limited=%d other=%d%n",
              instances.size(), round, counts.approved, counts.limited, counts.other);
          assertThat(counts.approved)
              .as("%d instances, round %d", instances.size(), round)
              .isEqualTo(BURST);
          assertThat(counts.other).isZero();
          assertEvery429HasRetryAfter(responses);
          assertThat(first.failures()).containsExactly(firstBefore);
          assertThat(second.failures()).containsExactly(secondBefore);
        }
      }
    }
  }

  /**
   * O banco para por mais que o prazo entre duas rodadas, como numa máquina parada: a rodada
   * seguinte cai inteira no balde local, que voltou cheio com o relógio, e aprova até a rajada.
   */
  @Test
  void roundAfterAPauseOfTheStoreApprovesUpToTheBurstAndNeverZero() throws Exception {
    assertThat(Counts.of(burst(api, bearer(f.x1Key), CONCURRENT)).approved).isPositive();

    freshBuckets(api);
    List<HttpResponse<String>> responses;
    try (Connection pause = db.admin();
        Statement statement = pause.createStatement()) {
      pause.setAutoCommit(false);
      statement.execute("LOCK TABLE public.rate_limit_bucket IN ACCESS EXCLUSIVE MODE");
      long pausedAt = System.nanoTime();
      try {
        responses = burst(api, bearer(f.x1Key), CONCURRENT);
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

  private void freshBuckets(ApiInstance instance) {
    freshBuckets(List.of(instance));
  }

  /**
   * Baldes globais e locais cheios, em todas as instâncias e no mesmo instante. Antes, espera os
   * comandos de quem já foi embora: um deles gastaria do balde novo. Sem o avanço do relógio, a
   * rodada herdaria o balde local gasto.
   */
  private void freshBuckets(List<ApiInstance> instances) {
    instances.forEach(ApiInstance::awaitIdle);
    db.clearRateLimitBuckets();
    Instant latest =
        instances.stream().map(each -> each.clock.instant()).max(Instant::compareTo).orElseThrow();
    instances.forEach(each -> each.clock.set(latest.plus(Duration.ofMinutes(1))));
  }

  /** A chave do balde desta aplicação, para as outras instâncias usarem as mesmas linhas. */
  private String bucketKey() {
    return environment.getRequiredProperty(HmacKeys.BUCKET_KEY);
  }

  /**
   * Faz toda gravação de balde rodar {@code action} antes. O {@code lock_timeout} fica desligado só
   * dentro da função, para ela poder esperar uma trava do teste.
   */
  private static void onBucketWrite(Connection admin, String action) throws Exception {
    try (Statement statement = admin.createStatement()) {
      statement.execute(
          "CREATE FUNCTION rls_test.on_bucket_write() RETURNS trigger LANGUAGE plpgsql"
              + " SET lock_timeout = 0 AS $$ BEGIN "
              + action
              + "; RETURN NEW; END $$");
      statement.execute(
          "CREATE TRIGGER on_bucket_write BEFORE INSERT OR UPDATE ON public.rate_limit_bucket"
              + " FOR EACH ROW EXECUTE FUNCTION rls_test.on_bucket_write()");
    }
  }

  private static void dropOnBucketWrite(Connection admin) throws Exception {
    try (Statement statement = admin.createStatement()) {
      statement.execute("DROP TRIGGER IF EXISTS on_bucket_write ON public.rate_limit_bucket");
      statement.execute("DROP FUNCTION IF EXISTS rls_test.on_bucket_write()");
    }
  }

  /** Tabela renomeada: balde local cheio para a credencial que a instância não viu. */
  @Test
  void renamedTableIsDecidedByTheLocalBucket() throws Exception {
    storeDownBurst(
        f.z1Key,
        "ALTER TABLE public.rate_limit_bucket RENAME TO rate_limit_bucket_away",
        "ALTER TABLE public.rate_limit_bucket_away RENAME TO rate_limit_bucket");
  }

  /** Privilégio retirado do {@code app_api}: balde local, como na tabela ausente. */
  @Test
  void revokedPrivilegeIsDecidedByTheLocalBucket() throws Exception {
    storeDownBurst(
        f.z2SandboxKey,
        "REVOKE ALL ON public.rate_limit_bucket FROM app_api",
        "GRANT SELECT, INSERT, UPDATE, DELETE ON public.rate_limit_bucket TO app_api");
  }

  private void storeDownBurst(Credential credential, String breakIt, String fixIt)
      throws Exception {
    double before = api.failures()[1];
    List<HttpResponse<String>> responses = new ArrayList<>();
    List<String> lines;
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement();
        CapturedLogs captured = CapturedLogs.start()) {
      statement.execute(breakIt);
      try {
        for (int i = 0; i <= BURST; i++) {
          responses.add(api.http.get(BAITS, bearer(credential)));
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
    assertThat(api.failures()[1] - before).isEqualTo(BURST + 1);
    assertThat(lines)
        .filteredOn(line -> line.contains("ratelimit_store_unavailable bucket=credential"))
        .hasSize(BURST + 1);
  }

  // Apoio

  private List<HttpResponse<String>> burst(ApiInstance instance, String authorization, int count)
      throws Exception {
    return burst(List.of(instance), authorization, count);
  }

  private List<HttpResponse<String>> burst(
      List<ApiInstance> instances, String authorization, int count) throws Exception {
    return collect(start(instances, authorization, count));
  }

  /** Requisições simultâneas, divididas por igual entre as instâncias. */
  private List<Future<HttpResponse<String>>> start(
      List<ApiInstance> instances, String authorization, int count) {
    CyclicBarrier barrier = new CyclicBarrier(count);
    List<Future<HttpResponse<String>>> pending = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      ApiHttp http = instances.get(i % instances.size()).http;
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
  private List<Future<HttpResponse<String>>> startSpread(ApiInstance instance, int count) {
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
            return instance.http.get(path, bearer(credential));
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
   * O que confere conta exata ou segura um comando. O {@code lock_timeout} é o de produção (100
   * ms), que o servidor conta, e por isso a trava da linha termina sempre em {@code contended}. O
   * {@code statement_timeout} e o prazo da requisição são de 30 s: com os de produção, a máquina
   * cheia levaria a decisão ao balde local fora da trava, e o comando segurado sairia antes de o
   * teste juntar as 100 requisições do grupo.
   *
   * <ol>
   *   <li>Com a linha da credencial travada por outra transação (pelo menos 2 s), 200 simultâneas
   *       dão no máximo 100 aprovadas, pelo balde local, sem 500; com a trava de pé, nenhuma
   *       conexão do limitador espera mais que {@value #LOCK_WAIT_LIMIT_MS} ms, nenhuma conexão
   *       fora do pool do limitador espera a linha, e o executor não passa de 4 threads, nem com
   *       uma rajada espalhada por outras dez credenciais ao mesmo tempo.
   *   <li>Durante a mesma trava, 10 requisições de outra credencial são decididas pelo balde
   *       global, sem falha registrada, cada uma em menos de {@value #VICTIM_LIMIT_MS} ms.
   *   <li>Com o comando da chave segurado pelo teste, a requisição que seria a 101ª do grupo recebe
   *       429 na hora, sem esperar o comando.
   *   <li>Cinco travas da linha com uma requisição decidida pelo balde global entre elas não
   *       devolvem ao balde local as fichas que ele já gastou.
   * </ol>
   */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @ApiRole
  @SpringBootTest(
      webEnvironment = WebEnvironment.RANDOM_PORT,
      properties = {
        TestEnvironments.OUTSIDE_LOCAL_MODE,
        TestEnvironments.LOOPBACK_ONLY,
        "okei.api.rate-limit.statement-timeout=30s",
        "okei.api.rate-limit.socket-timeout=60s",
        "okei.api.rate-limit.store-timeout=30s"
      })
  @Import(ApiTestConfiguration.class)
  class AmpleDeadline {

    /**
     * Espera máxima de uma conexão do limitador na trava: 20 vezes o {@code lock_timeout}, e longe
     * dos 30 s que ela duraria sem ele.
     */
    static final long LOCK_WAIT_LIMIT_MS = 2_000;

    /** Limite de latência de cada requisição da vítima, longe dos 30 s de quem espera o banco. */
    static final long VICTIM_LIMIT_MS = 5_000;

    /** Trava consultiva que segura o comando do limitador. */
    private static final int GATE = 4_401;

    @LocalServerPort int amplePort;

    @Autowired MeterRegistry ampleMeters;

    @Autowired CredentialRateLimiter ampleLimiter;

    @Autowired MutableClock ampleClock;

    ApiInstance ample;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
      ApiTestDatabase.register(registry, 10, 200);
    }

    @BeforeEach
    void warmUp() {
      ample = new ApiInstance(amplePort, ampleLimiter, ampleMeters, ampleClock);
      ample.warmUp(BAITS, bearer(f.x1ReadOnly));
      freshBuckets(ample);
    }

    /** Linha travada por outra transação, e uma vítima de outra credencial. */
    @Test
    void lockedRowIsDecidedLocallyWithoutHoldingConnectionsOrHurtingOthers() throws Exception {
      assertThat(
              ample
                  .http
                  .get(BAITS, bearer(f.x2Key))
                  .headers()
                  .firstValue(RateLimitHeaders.REMAINING))
          .contains("99");
      KeyCoalescer coalescer = ample.coalescer;
      long maxWaitMs = 0;
      List<String> outsiders = new ArrayList<>();
      int maxThreads = 0;
      List<HttpResponse<String>> attack;
      List<Long> victimMs = new ArrayList<>();
      List<HttpResponse<String>> victim = new ArrayList<>();
      double[] beforeVictim;
      double[] afterVictim;
      double contendedBefore = ample.failures()[0];
      List<HttpResponse<String>> spreadResponses = new ArrayList<>();
      try (Connection lock = db.admin();
          Connection watch = db.admin()) {
        lock.setAutoCommit(false);
        long lockedAt = System.nanoTime();
        try (Statement statement = lock.createStatement()) {
          statement.executeQuery("SELECT * FROM public.rate_limit_bucket FOR UPDATE").close();

          List<Future<HttpResponse<String>>> pending =
              start(List.of(ample), bearer(f.x2Key), CONCURRENT);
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

          beforeVictim = ample.failures();
          for (int i = 0; i < 10; i++) {
            long started = System.nanoTime();
            victim.add(ample.http.get(BAITS, bearer(f.y1Key)));
            victimMs.add(Duration.ofNanos(System.nanoTime() - started).toMillis());
          }
          afterVictim = ample.failures();

          // Várias chaves ao mesmo tempo, com a trava de pé: o executor não passa das vagas.
          List<Future<HttpResponse<String>>> spread = startSpread(ample, CONCURRENT);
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
          ample.failures()[0] - contendedBefore,
          maxWaitMs,
          maxThreads,
          victimMs);
      assertThat(counts.approved).isLessThanOrEqualTo(BURST);
      assertThat(counts.other).isZero();
      assertEvery429HasRetryAfter(attack);
      assertThat(ample.failures()[0] - contendedBefore).isPositive();
      assertThat(maxWaitMs).isLessThanOrEqualTo(LOCK_WAIT_LIMIT_MS);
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

    /** Travas alternadas com {@code ok}: o balde local gasta a rajada uma vez só. */
    @Test
    void repeatedLocksDoNotRefillTheLocalBucket() throws Exception {
      List<Integer> global = new ArrayList<>();
      List<Integer> local = new ArrayList<>();
      try (Connection lock = db.admin();
          Connection watch = db.admin();
          Statement statement = lock.createStatement()) {
        lock.setAutoCommit(false);
        for (int cycle = 0; cycle < 5; cycle++) {
          double[] before = ample.failures();
          global.add(ample.http.get(BAITS, bearer(f.y1Key)).statusCode());
          assertThat(ample.failures())
              .as("cycle %d decided by the store", cycle)
              .containsExactly(before);
          try {
            statement.executeQuery("SELECT * FROM public.rate_limit_bucket FOR UPDATE").close();
            List<HttpResponse<String>> responses = burst(ample, bearer(f.y1Key), CONCURRENT);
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

      System.out.printf(
          "RATE_LIMIT_CONCURRENCY repeated_locks global=%s local=%s%n", global, local);
      assertThat(global).containsOnly(200);
      assertThat(local).containsExactly(BURST - 1, 0, 0, 0, 0);
    }

    @Test
    void requestBeyondTheGroupIsRefusedAtOnceWithoutWaitingForTheCommand() throws Exception {
      ApiHttp client = ample.http;
      ApiTestDatabase database = ApiTestDatabase.get();
      String key = bearer(database.fixtures().x1Key);
      assertThat(client.get(BAITS, key).statusCode()).isEqualTo(200);
      KeyCoalescer coalescer = ample.coalescer;
      double queueFull = queueFull();
      ExecutorService group = Executors.newFixedThreadPool(BURST + 1);
      List<CompletableFuture<HttpResponse<String>>> pending = new ArrayList<>();
      HttpResponse<String> overflow;
      long overflowMs;
      try (Connection lock = database.admin();
          Connection watch = database.admin()) {
        lock.setAutoCommit(false);
        try (Statement statement = lock.createStatement()) {
          onBucketWrite(watch, "PERFORM pg_advisory_xact_lock(" + GATE + ")");
          statement.execute("SELECT pg_advisory_xact_lock(" + GATE + ")");
          pending.add(CompletableFuture.supplyAsync(() -> client.get(BAITS, key), group));
          long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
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
          dropOnBucketWrite(watch);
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
      return ampleMeters
          .find("okei.ratelimit.decision")
          .tags("bucket", "credential", "result", "queue_full")
          .counters()
          .stream()
          .mapToDouble(counter -> counter.count())
          .sum();
    }
  }

  /**
   * Teto local de 5 chaves, ocupado por cinco credenciais que o balde global decidiu. Uma hora
   * depois a tabela some, e a sexta credencial precisa de um balde local.
   */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @ApiRole
  @SpringBootTest(
      webEnvironment = WebEnvironment.RANDOM_PORT,
      properties = {
        TestEnvironments.OUTSIDE_LOCAL_MODE,
        TestEnvironments.LOOPBACK_ONLY,
        "okei.api.rate-limit.local-max-keys=5"
      })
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
