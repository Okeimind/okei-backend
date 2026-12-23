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
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.tenancy.TenantScope;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

/**
 * Falha do armazenamento dos baldes, com o gerenciador do Bucket4j trocado por um que lança, por um
 * que demora mais que o tempo máximo e por um que devolve a tabela ausente. Em cada caso o filtro
 * deixa a requisição seguir (o controller responde 200, nunca 500), sem cabeçalhos de limite, e
 * nunca responde 429 por engano, nem depois de muito mais requisições que a rajada. A métrica
 * {@code okei.ratelimit.store_failure} sobe com a classe do balde e o resultado, e o sinal {@code
 * ratelimit_store_unavailable} vai ao log sem identificador de credencial, organização, conta nem
 * IP. O gerenciador lento devolve a conexão que tirou quando a consulta é interrompida.
 */
class RateLimitStoreFailureTest {

  /** Prazo curto do gerenciador lento. */
  private static final Duration SHORT_TIMEOUT = Duration.ofMillis(50);

  /** Prazo folgado dos gerenciadores que lançam na hora: a carga da máquina não vira demora. */
  private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

  private static final int REQUESTS = 150;
  private static final String REMOTE_ADDRESS = "203.0.113.77";

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final RequestActor actor =
      new RequestActor(
          UUID.randomUUID(),
          TenantScope.account("production", UUID.randomUUID(), UUID.randomUUID()),
          null,
          Set.of("envelopes:read"));
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private final Logger guardLogger = (Logger) LoggerFactory.getLogger(StoreGuard.class);

  @BeforeEach
  void captureLogs() {
    logs.start();
    guardLogger.addAppender(logs);
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken(actor, null, List.of()));
  }

  @AfterEach
  void releaseLogs() {
    guardLogger.detachAppender(logs);
    SecurityContextHolder.clearContext();
  }

  @Test
  void throwingStoreLetsEveryRequestThroughWithoutLimit() throws Exception {
    FailingStore store =
        new FailingStore(() -> new BucketExecutionException(new SQLException("store down")));

    assertFailsOpen(store, "error");
  }

  @Test
  void missingTableLetsEveryRequestThroughWithoutLimit() throws Exception {
    FailingStore store =
        new FailingStore(() ->
            new BucketExecutionException(
                new SQLException("relation \"public.rate_limit_bucket\" does not exist", "42P01")));

    assertFailsOpen(store, "error");
  }

  @Test
  void slowStoreLetsTheRequestThroughAndReturnsItsConnection() throws Exception {
    SlowStore store = new SlowStore();
    try (CredentialRateLimiter limiter = limiter(store, SHORT_TIMEOUT)) {
      RateLimitFilter filter = new RateLimitFilter(limiter, JsonMapper.builder().build());

      for (int i = 0; i < 3; i++) {
        MockHttpServletResponse response = run(filter);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeaderNames()).noneMatch(name -> name.startsWith("X-RateLimit"));
      }

      // A consulta presa recebe a interrupção e devolve a conexão ao pool.
      assertThat(store.released.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(store.connections.get()).isZero();
      assertThat(failures("timeout")).isEqualTo(3);
      assertThat(signals()).hasSize(3);
    }
  }

  @Test
  void failingStoreNeverAnswersTooManyRequestsAcrossAllFailureKinds() throws Exception {
    for (Supplier<RuntimeException> failure :
        List.<Supplier<RuntimeException>>of(
            () -> new BucketExecutionException("unavailable"),
            () -> new IllegalStateException("unexpected"),
            () -> new BucketExecutionException(new SQLException("permission denied", "42501")))) {
      try (CredentialRateLimiter limiter = limiter(new FailingStore(failure))) {
        RateLimitFilter filter = new RateLimitFilter(limiter, JsonMapper.builder().build());
        for (int i = 0; i < REQUESTS; i++) {
          assertThat(run(filter).getStatus()).isEqualTo(200);
        }
      }
    }
    assertThat(failures("error")).isEqualTo(3.0 * REQUESTS);
  }

  /** Controle: com o armazenamento de pé, a mesma montagem dá 429 depois da rajada. */
  @Test
  void workingStoreLimitsAfterTheBurst() throws Exception {
    try (CredentialRateLimiter limiter = limiter(new MemoryStore())) {
      RateLimitFilter filter = new RateLimitFilter(limiter, JsonMapper.builder().build());
      for (int i = 0; i < 100; i++) {
        assertThat(run(filter).getStatus()).isEqualTo(200);
      }

      MockHttpServletResponse refused = run(filter);

      assertThat(refused.getStatus()).isEqualTo(429);
      assertThat(refused.getHeader("Retry-After")).isEqualTo("1");
      assertThat(refused.getContentAsString()).contains("\"code\":\"rate_limited\"");
    }
  }

  private void assertFailsOpen(AbstractProxyManager<byte[]> store, String result) throws Exception {
    try (CredentialRateLimiter limiter = limiter(store)) {
      RateLimitFilter filter = new RateLimitFilter(limiter, JsonMapper.builder().build());
      for (int i = 0; i < REQUESTS; i++) {
        MockHttpServletResponse response = run(filter);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Retry-After")).isNull();
        assertThat(response.getHeaderNames()).noneMatch(name -> name.startsWith("X-RateLimit"));
      }
    }
    assertThat(failures(result)).isEqualTo(REQUESTS);
    assertThat(signals()).hasSize(REQUESTS);
  }

  private CredentialRateLimiter limiter(AbstractProxyManager<byte[]> store) {
    return limiter(store, LONG_TIMEOUT);
  }

  private CredentialRateLimiter limiter(AbstractProxyManager<byte[]> store, Duration timeout) {
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    return new CredentialRateLimiter(
        new BucketKeys(key),
        new RateLimitPolicyResolver(RateLimitPolicySource.DEFAULT, registry),
        new BucketStateRepository(store),
        new StoreGuard(timeout, registry));
  }

  /** Uma requisição pelo filtro; o controller de mentira responde 200. */
  private MockHttpServletResponse run(RateLimitFilter filter) throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/test/baits");
    request.setRemoteAddr(REMOTE_ADDRESS);
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain controller =
        (req, res) -> ((HttpServletResponse) res).setStatus(HttpServletResponse.SC_OK);
    filter.doFilter(request, response, controller);
    return response;
  }

  private double failures(String result) {
    return registry
        .find(StoreGuard.STORE_FAILURE_METRIC)
        .tags("bucket", "credential", "result", result)
        .counters()
        .stream()
        .mapToDouble(counter -> counter.count())
        .sum();
  }

  /** As linhas do sinal, conferidas contra os identificadores do ator e o IP. */
  private List<String> signals() {
    List<String> lines =
        logs.list.stream()
            .map(ILoggingEvent::getFormattedMessage)
            .filter(line -> line.startsWith(StoreGuard.SIGNAL))
            .toList();
    TenantScope scope = actor.scope();
    for (String line : lines) {
      assertThat(line)
          .doesNotContain(actor.credentialId().toString())
          .doesNotContain(scope.organizationId().toString())
          .doesNotContain(String.valueOf(scope.accountId()))
          .doesNotContain(REMOTE_ADDRESS)
          .matches(StoreGuard.SIGNAL + " bucket=credential result=[a-z]+");
    }
    for (Meter meter : registry.getMeters()) {
      assertThat(meter.getId().getTags())
          .allSatisfy(tag -> assertThat(tag.getKey()).isIn("bucket", "result"));
    }
    return lines;
  }

  /** Gerenciador que só lança. */
  private static class FailingStore extends AbstractProxyManager<byte[]> {

    private final Supplier<RuntimeException> failure;

    FailingStore(Supplier<RuntimeException> failure) {
      super(ClientSideConfig.getDefault());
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

  /**
   * Gerenciador que tira uma "conexão" e fica preso até ser interrompido, como uma consulta que
   * espera a trava; no fim devolve a conexão.
   */
  private static final class SlowStore extends FailingStore {

    final AtomicInteger connections = new AtomicInteger();
    final CountDownLatch released = new CountDownLatch(3);
    private final CountDownLatch never = new CountDownLatch(1);

    SlowStore() {
      super(() -> new IllegalStateException("not used"));
    }

    @Override
    protected <T> CommandResult<T> execute(byte[] key, Request<T> request) {
      connections.incrementAndGet();
      try {
        never.await(1, TimeUnit.MINUTES);
        throw new IllegalStateException("the slow store was not interrupted");
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new BucketExecutionException(interrupted);
      } finally {
        connections.decrementAndGet();
        released.countDown();
      }
    }
  }

  /**
   * Controle em memória: o mesmo comando do Bucket4j sobre um estado guardado num mapa, sem banco,
   * com o tempo de um relógio parado.
   */
  private static final class MemoryStore extends FailingStore {

    private final Map<String, byte[]> states = new ConcurrentHashMap<>();

    MemoryStore() {
      super(() -> new IllegalStateException("not used"));
    }

    @Override
    protected synchronized <T> CommandResult<T> execute(byte[] key, Request<T> request) {
      String id = HexFormat.of().formatHex(key);
      byte[] state = states.get(id);
      MutableBucketEntry entry = new MutableBucketEntry(state);
      CommandResult<T> result = request.getCommand().execute(entry, 0L);
      if (entry.isStateModified()) {
        states.put(id, entry.getStateBytes(request.getBackwardCompatibilityVersion()));
      }
      return result;
    }
  }
}
