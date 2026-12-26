package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.bucket4j.BucketExceptions.BucketExecutionException;
import io.github.bucket4j.distributed.proxy.AbstractProxyManager;
import io.github.bucket4j.distributed.proxy.ClientSideConfig;
import io.github.bucket4j.distributed.remote.CommandResult;
import io.github.bucket4j.distributed.remote.MutableBucketEntry;
import io.github.bucket4j.distributed.remote.Request;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository.ClockTimeMeter;
import io.github.okeimind.api.internal.ratelimit.KeyCoalescer;
import io.github.okeimind.iam.CredentialIdentity;
import io.github.okeimind.shared.MutableClock;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Falha, disputa e falta de vaga do armazenamento dos baldes, com o gerenciador do Bucket4j trocado
 * por um que lança, que devolve a tabela ausente, que devolve 55P03 (o {@code lock_timeout}), que
 * demora mais que o prazo e por um que segura a única vaga do executor. Em cada caso, nenhuma
 * decisão lança (a requisição não vira 500), e quem decide é o balde local da instância: as 100
 * primeiras passam e a 101ª recebe 429, com {@code Retry-After}. A métrica sobe com a classe do
 * balde e o resultado; o sinal {@code ratelimit_store_unavailable} sai para {@code unavailable} e
 * {@code saturated}, nunca para {@code contended}, e sem identificador nem endereço. Cada classe
 * tem o seu mapa local: com ele no teto, a chave nova segue sem limite na credencial e na página de
 * assinatura e divide o balde de transbordo no validador e nas tentativas inválidas. O relógio é o
 * simulado.
 */
class RateLimitStoreFailureTest {

  /** Prazo folgado dos gerenciadores que falham na hora: a carga da máquina não vira demora. */
  private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

  /** Prazo curto dos casos que esperam o prazo vencer. */
  private static final Duration SHORT_TIMEOUT = Duration.ofMillis(20);

  private static final int BURST = 100;

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final MutableClock clock =
      new MutableClock(Instant.parse("2026-12-23T10:00:00Z"), ZoneOffset.UTC);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private final Logger signalLogger = (Logger) LoggerFactory.getLogger(RateLimitSignals.class);
  private final List<AutoCloseable> opened = new ArrayList<>();

  @BeforeEach
  void captureLogs() {
    logs.start();
    signalLogger.addAppender(logs);
  }

  @AfterEach
  void release() throws Exception {
    signalLogger.detachAppender(logs);
    for (AutoCloseable each : opened) {
      each.close();
    }
  }

  @Test
  void throwingStoreIsDecidedByTheLocalBucket() {
    CredentialRateLimiter limiter =
        limiter(
            new FailingStore(() -> new BucketExecutionException(new SQLException("down"))),
            LONG_TIMEOUT,
            4,
            1_000);

    assertLocalBurst(limiter, identity());
    assertThat(failures("unavailable")).isEqualTo(BURST + 1);
    assertThat(signals()).hasSize(BURST + 1);
  }

  @Test
  void missingTableIsDecidedByTheLocalBucket() {
    CredentialRateLimiter limiter =
        limiter(
            new FailingStore(() ->
                new BucketExecutionException(
                    new SQLException(
                        "relation \"public.rate_limit_bucket\" does not exist", "42P01"))),
            LONG_TIMEOUT,
            4,
            1_000);

    assertLocalBurst(limiter, identity());
    assertThat(failures("unavailable")).isEqualTo(BURST + 1);
  }

  /** A disputa da linha é decidida pelo balde local e conta só na métrica, sem linha de log. */
  @Test
  void contendedRowIsDecidedLocallyWithoutLogLines() {
    CredentialRateLimiter limiter =
        limiter(
            new FailingStore(() ->
                new BucketExecutionException(
                    new SQLException("canceling statement due to lock timeout", "55P03"))),
            LONG_TIMEOUT,
            4,
            1_000);

    assertLocalBurst(limiter, identity());
    assertThat(failures("contended")).isEqualTo(BURST + 1);
    assertThat(failures("unavailable")).isZero();
    assertThat(signals()).isEmpty();
  }

  /**
   * Comando que não volta no prazo: a requisição é decidida pelo balde local no prazo, e o comando
   * preso fica sozinho no banco (as outras requisições da chave esperam no grupo, sem novo
   * comando). Depois que o comando preso volta, a vaga se libera: uma requisição nova volta a ser
   * decidida pelo balde global, sem nenhuma falha a mais.
   */
  @Test
  void slowStoreIsDecidedLocallyWithinTheDeadlineAndFreesItsSlot() throws Exception {
    HoldingStore store = new HoldingStore();
    CredentialRateLimiter limiter = limiter(store, SHORT_TIMEOUT, 1, 1_000);
    CredentialIdentity identity = identity();

    assertLocalBurst(limiter, identity);

    assertThat(failures("unavailable")).isEqualTo(BURST + 1);
    assertThat(store.calls.get()).isEqualTo(1);
    store.release.countDown();
    assertThat(store.returned.await(10, TimeUnit.SECONDS)).isTrue();
    // A vaga volta quando o comando preso termina; até lá, a requisição nova sai em saturated.
    boolean global = false;
    for (int attempt = 0; attempt < 500 && !global; attempt++) {
      double before = allFailures();
      RateLimitDecision decision = limiter.consume(identity());
      global = allFailures() == before;
      if (global) {
        assertThat(decision).isInstanceOf(RateLimitDecision.Allowed.class);
      }
    }
    assertThat(global).as("a request decided by the global bucket after the release").isTrue();
  }

  /** Sem vaga no executor dentro do prazo: {@code saturated}, decidido pelo balde local. */
  @Test
  void executorWithoutASlotIsSaturatedAndDecidedLocally() throws Exception {
    HoldingStore store = new HoldingStore();
    CredentialRateLimiter limiter = limiter(store, SHORT_TIMEOUT, 1, 1_000);
    CompletableFuture<RateLimitDecision> holder =
        CompletableFuture.supplyAsync(() -> limiter.consume(identity()));
    assertThat(store.entered.await(10, TimeUnit.SECONDS)).isTrue();

    assertLocalBurst(limiter, identity());

    assertThat(failures("saturated")).isEqualTo(BURST + 1);
    assertThat(signals()).filteredOn(line -> line.endsWith("result=saturated")).hasSize(BURST + 1);
    store.release.countDown();
    assertThat(holder.get(10, TimeUnit.SECONDS)).isNotNull();
  }

  /** Teto de chaves locais cheio: a chave nova segue sem limite, sem 429, e a métrica conta. */
  @Test
  void fullLocalBucketsLetTheNewKeyThroughWithoutLimit() {
    CredentialRateLimiter limiter =
        limiter(new FailingStore(() -> new BucketExecutionException("down")), LONG_TIMEOUT, 4, 1);
    assertThat(limiter.consume(identity())).isInstanceOf(RateLimitDecision.Allowed.class);

    CredentialIdentity other = identity();
    for (int i = 0; i < BURST * 2; i++) {
      assertThat(limiter.consume(other)).isEqualTo(new RateLimitDecision.Unlimited());
    }
    assertThat(localFull(BucketClass.CREDENTIAL)).isEqualTo(BURST * 2);
  }

  /**
   * Com o mapa da classe no teto, as chaves novas do validador e das tentativas inválidas dividem o
   * balde de transbordo: passa a capacidade da classe, e a seguinte recebe 429 com espera. Quem já
   * tem balde continua no seu. Um minuto depois, o transbordo está cheio de novo.
   */
  @ParameterizedTest
  @EnumSource(
      names = {
        "PUBLIC_VALIDATOR_CODE",
        "PUBLIC_VALIDATOR_FILE",
        "AUTH_FAILURE_IP",
        "AUTH_FAILURE_KEY_ID"
      })
  void newKeysOfAFullClassShareTheOverflowBucket(BucketClass bucketClass) {
    PerMinutePolicy policy = new PerMinutePolicy(5);
    ClassLimiter limiter = failingLimiters().of(bucketClass, 2);
    byte[] known = newKey();
    consume(limiter, known, policy);
    consume(limiter, newKey(), policy);

    for (int round = 0; round < 2; round++) {
      for (int i = 0; i < 5; i++) {
        assertThat(consume(limiter, newKey(), policy))
            .isInstanceOf(RateLimitDecision.Allowed.class);
      }
      RateLimitDecision refused = consume(limiter, newKey(), policy);
      assertThat(refused).isInstanceOf(RateLimitDecision.Limited.class);
      assertThat(((RateLimitDecision.Limited) refused).retryAfter())
          .isEqualTo(Duration.ofSeconds(12));
      assertThat(consume(limiter, known, policy)).isInstanceOf(RateLimitDecision.Allowed.class);
      assertThat(localFull(bucketClass)).isEqualTo(6 * (round + 1));

      clock.advance(Duration.ofMinutes(1));
      // Os dois lugares do mapa voltam a ficar ocupados antes da segunda rodada.
      consume(limiter, known, policy);
      consume(limiter, newKey(), policy);
    }
  }

  /** Na credencial e na página de assinatura, a chave nova segue sem limite e sem 429. */
  @ParameterizedTest
  @EnumSource(names = {"CREDENTIAL", "PUBLIC_TOKEN_OTP", "PUBLIC_SIGN"})
  void newKeysOfAFullSigningClassFollowWithoutLimit(BucketClass bucketClass) {
    PerMinutePolicy policy = new PerMinutePolicy(5);
    ClassLimiter limiter = failingLimiters().of(bucketClass, 1);
    consume(limiter, newKey(), policy);

    byte[] other = newKey();
    for (int i = 0; i < 20; i++) {
      assertThat(consume(limiter, other, policy)).isEqualTo(new RateLimitDecision.Unlimited());
    }
    assertThat(localFull(bucketClass)).isEqualTo(20);
  }

  /** Acima do teto de linhas novas, o endereço divide o balde de transbordo da classe. */
  @ParameterizedTest
  @EnumSource(names = {"PUBLIC_VALIDATOR_CODE", "PUBLIC_VALIDATOR_FILE", "AUTH_FAILURE_IP"})
  void newAddressesWithoutARowShareTheOverflowBucket(BucketClass bucketClass) {
    PerMinutePolicy policy = new PerMinutePolicy(5);
    ClassLimiter limiter = failingLimiters().of(bucketClass, 1_000, key -> false);

    for (int i = 0; i < 5; i++) {
      assertThat(consume(limiter, newKey(), policy)).isInstanceOf(RateLimitDecision.Allowed.class);
    }
    RateLimitDecision refused = consume(limiter, newKey(), policy);

    assertThat(refused).isInstanceOf(RateLimitDecision.Limited.class);
    assertThat(((RateLimitDecision.Limited) refused).retryAfter())
        .isEqualTo(Duration.ofSeconds(12));
    assertThat(localFull(bucketClass)).isEqualTo(6);
  }

  /** Na página de assinatura, o endereço sem linha segue sem limite. */
  @ParameterizedTest
  @EnumSource(names = {"PUBLIC_TOKEN_OTP", "PUBLIC_SIGN"})
  void newAddressesWithoutARowFollowWithoutLimitOnTheSigningPage(BucketClass bucketClass) {
    ClassLimiter limiter = failingLimiters().of(bucketClass, 1_000, key -> false);

    byte[] address = newKey();
    for (int i = 0; i < 20; i++) {
      assertThat(consume(limiter, address, new PerMinutePolicy(5)))
          .isEqualTo(new RateLimitDecision.Unlimited());
    }
    assertThat(localFull(bucketClass)).isEqualTo(20);
  }

  /** Encher uma classe até o teto não tira lugar das outras: a credencial tem o seu balde. */
  @Test
  void fillingAnotherClassDoesNotChangeTheDecisionOfTheCredential() {
    ClassLimiters limiters = failingLimiters();
    ClassLimiter failures = limiters.of(BucketClass.AUTH_FAILURE_IP, 3);
    ClassLimiter credentials = limiters.of(BucketClass.CREDENTIAL, 3);
    PerMinutePolicy policy = new PerMinutePolicy(30);
    for (int i = 0; i < 3 + 30; i++) {
      assertThat(consume(failures, newKey(), policy)).isInstanceOf(RateLimitDecision.Allowed.class);
    }
    assertThat(consume(failures, newKey(), policy)).isInstanceOf(RateLimitDecision.Limited.class);

    byte[] credential = newKey();
    for (int i = 0; i < BURST; i++) {
      assertThat(consume(credentials, credential, RateLimitPolicy.DEFAULT))
          .isEqualTo(
              new RateLimitDecision.Allowed(
                  new RateLimitQuota(600, BURST - 1 - i, i == BURST - 1 ? 1 : 0)));
    }
    assertThat(consume(credentials, credential, RateLimitPolicy.DEFAULT))
        .isInstanceOf(RateLimitDecision.Limited.class);
    assertThat(localFull(BucketClass.CREDENTIAL)).isZero();
  }

  /**
   * Com o armazenamento fora do ar, as falhas de autenticação de um endereço continuam limitadas: a
   * 31ª recebe 429 do balde local, e a credencial correta segue no balde dela.
   */
  @Test
  void thirtyFirstFailureOfAnAddressIsRefusedByTheLocalBucket() {
    ClassLimiters limiters = failingLimiters();
    BucketKeys keys = new BucketKeys(newKey());
    PerMinutePolicy policy = new PerMinutePolicy(30);
    AuthFailureLimiter failures =
        new AuthFailureLimiter(
            keys,
            AddressRateLimitPropertiesTest.bound(Map.of())
                .clientIpResolver(new SimpleMeterRegistry()),
            new AddressLimiter(
                keys,
                BucketClass.AUTH_FAILURE_IP,
                policy,
                limiters.of(BucketClass.AUTH_FAILURE_IP, 1_000),
                AddressAdmission.ANY,
                limiters.prefixes(keys, BucketClass.AUTH_FAILURE_IP, policy, 1_000)),
            limiters.of(BucketClass.AUTH_FAILURE_KEY_ID, 1_000),
            policy);
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setRemoteAddr("203.0.113.7");

    for (int i = 0; i < 30; i++) {
      assertThat(failures.failed(request, "key-" + i)).as("failure %d", i + 1).isEmpty();
    }

    assertThat(failures.failed(request, "key-31")).contains(Duration.ofSeconds(2));
    ClassLimiter credentials = limiters.of(BucketClass.CREDENTIAL, 1_000);
    assertThat(consume(credentials, newKey(), RateLimitPolicy.DEFAULT))
        .isInstanceOf(RateLimitDecision.Allowed.class);
  }

  /** Controle: com o armazenamento de pé, a mesma montagem decide pelo balde global. */
  @Test
  void workingStoreDecidesWithTheGlobalBucket() {
    CredentialRateLimiter limiter = limiter(new MemoryStore(), LONG_TIMEOUT, 4, 1_000);
    CredentialIdentity identity = identity();

    for (int i = 0; i < BURST; i++) {
      assertThat(limiter.consume(identity)).isInstanceOf(RateLimitDecision.Allowed.class);
    }
    RateLimitDecision refused = limiter.consume(identity);

    assertThat(refused).isInstanceOf(RateLimitDecision.Limited.class);
    assertThat(registry.find(RateLimitSignals.STORE_FAILURE_METRIC).counters()).isEmpty();
  }

  /**
   * O balde local nasce com o último saldo que a instância viu no balde global: depois de 98 fichas
   * gastas no global, a falha deixa passar só mais 2.
   */
  @Test
  void localBucketStartsFromTheLastBalanceSeen() {
    FlippingStore store = new FlippingStore();
    CredentialRateLimiter limiter = limiter(store, LONG_TIMEOUT, 4, 1_000);
    CredentialIdentity identity = identity();
    for (int i = 0; i < 98; i++) {
      assertThat(limiter.consume(identity)).isInstanceOf(RateLimitDecision.Allowed.class);
    }

    store.failing = true;

    assertThat(limiter.consume(identity))
        .isEqualTo(new RateLimitDecision.Allowed(new RateLimitQuota(600, 1, 0)));
    assertThat(limiter.consume(identity))
        .isEqualTo(new RateLimitDecision.Allowed(new RateLimitQuota(600, 0, 1)));
    assertThat(limiter.consume(identity)).isInstanceOf(RateLimitDecision.Limited.class);
  }

  /** As 100 primeiras passam pelo balde local, a 101ª recebe 429 com espera positiva. */
  private void assertLocalBurst(CredentialRateLimiter limiter, CredentialIdentity identity) {
    for (int i = 0; i < BURST; i++) {
      RateLimitDecision decision = limiter.consume(identity);
      assertThat(decision).as("request %d", i + 1).isInstanceOf(RateLimitDecision.Allowed.class);
      assertThat(((RateLimitDecision.Allowed) decision).quota().remaining())
          .isEqualTo(BURST - 1 - i);
    }
    RateLimitDecision refused = limiter.consume(identity);
    assertThat(refused).isInstanceOf(RateLimitDecision.Limited.class);
    assertThat(((RateLimitDecision.Limited) refused).retryAfter()).isPositive();
  }

  private CredentialRateLimiter limiter(
      AbstractProxyManager<byte[]> store, Duration timeout, int slots, int localMaxKeys) {
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    return new CredentialRateLimiter(
        new BucketKeys(key),
        new RateLimitPolicyResolver(RateLimitPolicySource.DEFAULT, registry),
        limiters(store, timeout, slots).of(BucketClass.CREDENTIAL, localMaxKeys));
  }

  private ClassLimiters limiters(AbstractProxyManager<byte[]> store, Duration timeout, int slots) {
    KeyCoalescer coalescer = new KeyCoalescer(new BucketStateRepository(store), slots, 1_000);
    LimiterStore shared = new LimiterStore(coalescer, null, timeout, coalescer::close);
    opened.add(shared);
    return new ClassLimiters(shared, new RateLimitSignals(registry), new ClockTimeMeter(clock));
  }

  private ClassLimiters failingLimiters() {
    return limiters(
        new FailingStore(() -> new BucketExecutionException(new SQLException("down"))),
        LONG_TIMEOUT,
        4);
  }

  private static RateLimitDecision consume(ClassLimiter limiter, byte[] key, BucketPolicy policy) {
    return limiter.consume(key, policy, limiter.deadline());
  }

  private static byte[] newKey() {
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    return key;
  }

  private static CredentialIdentity identity() {
    return new CredentialIdentity(UUID.randomUUID(), "production", UUID.randomUUID(), null);
  }

  private double localFull(BucketClass bucketClass) {
    return registry
        .find(RateLimitSignals.DECISION_METRIC)
        .tags("bucket", bucketClass.label(), "result", "local_full")
        .counters()
        .stream()
        .mapToDouble(counter -> counter.count())
        .sum();
  }

  private double allFailures() {
    return registry.find(RateLimitSignals.STORE_FAILURE_METRIC).counters().stream()
        .mapToDouble(counter -> counter.count())
        .sum();
  }

  private double failures(String result) {
    return registry
        .find(RateLimitSignals.STORE_FAILURE_METRIC)
        .tags("bucket", "credential", "result", result)
        .counters()
        .stream()
        .mapToDouble(counter -> counter.count())
        .sum();
  }

  /** As linhas do sinal, conferidas contra o formato e os rótulos das métricas. */
  private List<String> signals() {
    List<String> lines =
        logs.list.stream()
            .map(ILoggingEvent::getFormattedMessage)
            .filter(line -> line.startsWith(RateLimitSignals.SIGNAL))
            .toList();
    for (String line : lines) {
      assertThat(line).matches(RateLimitSignals.SIGNAL + " bucket=credential result=[a-z]+");
    }
    for (Meter meter : registry.getMeters()) {
      assertThat(meter.getId().getTags())
          .allSatisfy(tag -> assertThat(tag.getKey()).isIn("bucket", "result"));
    }
    return lines;
  }

  /** Gerenciador que só lança. */
  private class FailingStore extends AbstractProxyManager<byte[]> {

    private final Supplier<RuntimeException> failure;

    FailingStore(Supplier<RuntimeException> failure) {
      super(ClientSideConfig.getDefault().withClientClock(new ClockTimeMeter(clock)));
      this.failure = failure;
    }

    @Override
    protected <T> CommandResult<T> execute(byte[] key, Request<T> request) {
      throw failure.get();
    }

    @Override
    protected <T> CompletableFuture<CommandResult<T>> executeAsync(byte[] key, Request<T> request) {
      throw new UnsupportedOperationException();
    }

    @Override
    protected CompletableFuture<Void> removeAsync(byte[] key) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void removeProxy(byte[] key) {}

    @Override
    public boolean isAsyncModeSupported() {
      return false;
    }
  }

  /** Gerenciador em memória: o mesmo comando do Bucket4j sobre um mapa, com o tempo parado. */
  private class MemoryStore extends FailingStore {

    private final Map<String, byte[]> states = new ConcurrentHashMap<>();

    MemoryStore() {
      super(() -> new IllegalStateException("not used"));
    }

    @Override
    protected synchronized <T> CommandResult<T> execute(byte[] key, Request<T> request) {
      String id = HexFormat.of().formatHex(key);
      MutableBucketEntry entry = new MutableBucketEntry(states.get(id));
      Long now = request.getClientSideTime();
      CommandResult<T> result = request.getCommand().execute(entry, now == null ? 0L : now);
      if (entry.isStateModified()) {
        states.put(id, entry.getStateBytes(request.getBackwardCompatibilityVersion()));
      }
      return result;
    }
  }

  /** Em memória até {@link #failing}; depois disso, lança. */
  private final class FlippingStore extends MemoryStore {

    volatile boolean failing;

    @Override
    protected synchronized <T> CommandResult<T> execute(byte[] key, Request<T> request) {
      if (failing) {
        throw new BucketExecutionException(new SQLException("down"));
      }
      return super.execute(key, request);
    }
  }

  /**
   * Gerenciador que segura o primeiro comando até {@link #release}, como uma consulta presa no
   * banco; os seguintes respondem em memória.
   */
  private final class HoldingStore extends MemoryStore {

    final AtomicInteger calls = new AtomicInteger();
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final CountDownLatch returned = new CountDownLatch(1);

    @Override
    protected <T> CommandResult<T> execute(byte[] key, Request<T> request) {
      if (calls.incrementAndGet() == 1) {
        entered.countDown();
        try {
          release.await(1, TimeUnit.MINUTES);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        } finally {
          returned.countDown();
        }
      }
      return super.execute(key, request);
    }
  }
}
