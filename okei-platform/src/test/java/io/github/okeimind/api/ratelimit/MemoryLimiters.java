package io.github.okeimind.api.ratelimit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.zaxxer.hikari.HikariDataSource;
import io.github.bucket4j.distributed.proxy.AbstractProxyManager;
import io.github.bucket4j.distributed.proxy.ClientSideConfig;
import io.github.bucket4j.distributed.remote.CommandResult;
import io.github.bucket4j.distributed.remote.MutableBucketEntry;
import io.github.bucket4j.distributed.remote.Request;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository.ClockTimeMeter;
import io.github.okeimind.api.internal.ratelimit.KeyCoalescer;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.PublicRouteClass;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Os limitadores por endereço que a {@link RateLimitConfiguration} monta, com as propriedades
 * dadas, sobre uma tabela em memória: o endereço novo cria linha até o teto do minuto, e quem já
 * tem linha é reconhecido por ela. O relógio é o simulado.
 */
final class MemoryLimiters implements AutoCloseable {

  /** As classes por endereço, as que têm balde por bloco. */
  static final List<BucketClass> BY_ADDRESS =
      List.of(
          BucketClass.PUBLIC_TOKEN_OTP,
          BucketClass.PUBLIC_SIGN,
          BucketClass.PUBLIC_VALIDATOR_CODE,
          BucketClass.PUBLIC_VALIDATOR_FILE,
          BucketClass.AUTH_FAILURE_IP);

  final MutableClock clock =
      new MutableClock(Instant.parse("2026-12-24T10:00:00Z"), ZoneOffset.UTC);
  final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  final Map<String, byte[]> rows = new ConcurrentHashMap<>();

  /** Consultas e comandos que chegaram ao armazenamento. */
  final AtomicInteger storeCalls = new AtomicInteger();

  /** Com o armazenamento fora do ar, quem decide é o balde local. */
  volatile boolean down;

  private final KeyCoalescer coalescer =
      new KeyCoalescer(new BucketStateRepository(new MemoryTable()), 4, 1_000);
  private final PublicRouteRateLimiter publicRoutes;
  private final AuthFailureLimiter failures;

  MemoryLimiters(Map<String, String> properties) {
    AddressRateLimitProperties bound = AddressRateLimitPropertiesTest.bound(properties);
    LimiterStore store =
        new LimiterStore(coalescer, dataSource(), Duration.ofSeconds(10), coalescer::close);
    ClassLimiters limiters =
        new ClassLimiters(store, new RateLimitSignals(registry), new ClockTimeMeter(clock));
    BucketKeys keys = new BucketKeys(TestLimiters.randomBytes());
    ClientIpResolver addresses = bound.clientIpResolver(registry);
    RateLimitConfiguration configuration = new RateLimitConfiguration();
    publicRoutes =
        configuration.publicRouteRateLimiter(keys, addresses, store, limiters, bound, clock);
    failures = configuration.authFailureLimiter(keys, addresses, store, limiters, bound, clock);
  }

  /** A propriedade {@code name} de uma classe por endereço. */
  static String property(BucketClass bucketClass, String name) {
    String prefix =
        bucketClass == BucketClass.AUTH_FAILURE_IP
            ? "auth-failures.per-ip"
            : "public-routes." + routeClass(bucketClass).name().toLowerCase().replace('_', '-');
    return "okei.ratelimit." + prefix + "." + name;
  }

  /** O valor por minuto padrão de uma classe por endereço. */
  static int perMinute(BucketClass bucketClass) {
    return switch (bucketClass) {
      case PUBLIC_VALIDATOR_CODE -> 20;
      case PUBLIC_VALIDATOR_FILE -> 5;
      default -> 30;
    };
  }

  /** A espera do 429 de uma requisição do endereço na classe; vazio quando ela passa. */
  Optional<Duration> consume(BucketClass bucketClass, String address) {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setRemoteAddr(address);
    if (bucketClass == BucketClass.AUTH_FAILURE_IP) {
      return failures.failed(request, null);
    }
    return publicRoutes.consume(routeClass(bucketClass), request)
            instanceof RateLimitDecision.Limited limited
        ? Optional.of(limited.retryAfter())
        : Optional.empty();
  }

  /** Quantas de {@code requests} requisições passam, cada uma de uma rede de 64 bits do bloco. */
  int passed(BucketClass bucketClass, String block, int requests) {
    int passed = 0;
    for (int i = 0; i < requests; i++) {
      if (consume(bucketClass, network(block, i)).isEmpty()) {
        passed++;
      }
    }
    return passed;
  }

  /** O {@code i}-ésimo bloco de 48 bits. */
  static String block(int i) {
    return "2001:db8:" + Integer.toHexString(i + 1);
  }

  /** Um endereço da {@code i}-ésima rede de 64 bits do bloco de 48 {@code block}. */
  static String network(String block, int i) {
    return block + ":" + Integer.toHexString(i + 1) + "::1";
  }

  /** O texto de cada limitador. */
  String toStrings() {
    return publicRoutes + "\n" + failures;
  }

  double decisions(BucketClass bucketClass, String result) {
    return count("okei.ratelimit.decision", bucketClass, "result", result);
  }

  /** Blocos que chegaram a {@code networks} redes diferentes no minuto. */
  double blocksWithAtLeast(BucketClass bucketClass, int networks) {
    return count("okei.ratelimit.prefix_networks", bucketClass, "at_least", "" + networks);
  }

  private double count(String metric, BucketClass bucketClass, String tag, String value) {
    Counter counter =
        registry.find(metric).tags("bucket", bucketClass.label(), tag, value).counter();
    return counter == null ? 0 : counter.count();
  }

  private static PublicRouteClass routeClass(BucketClass bucketClass) {
    for (PublicRouteClass each : PublicRouteClass.values()) {
      if (BucketClass.of(each) == bucketClass) {
        return each;
      }
    }
    throw new IllegalArgumentException(bucketClass + " is not a public route class");
  }

  @Override
  public void close() {
    coalescer.close();
  }

  /** Só a consulta de uma chave pela chave primária, sobre {@link #rows}. */
  private HikariDataSource dataSource() {
    HikariDataSource source = mock(HikariDataSource.class, withSettings().stubOnly());
    try {
      when(source.getConnection()).thenAnswer(call -> connection());
    } catch (SQLException impossible) {
      throw new IllegalStateException(impossible);
    }
    return source;
  }

  private Connection connection() throws SQLException {
    storeCalls.incrementAndGet();
    if (down) {
      throw new SQLException("store down");
    }
    Connection connection = mock(Connection.class, withSettings().stubOnly());
    PreparedStatement statement = mock(PreparedStatement.class, withSettings().stubOnly());
    ResultSet row = mock(ResultSet.class, withSettings().stubOnly());
    when(connection.prepareStatement(anyString())).thenReturn(statement);
    when(statement.executeQuery()).thenReturn(row);
    doAnswer(
            call -> {
              boolean known = rows.containsKey(id(call.getArgument(1)));
              when(row.next()).thenReturn(known);
              return null;
            })
        .when(statement)
        .setBytes(anyInt(), any());
    return connection;
  }

  private static String id(byte[] key) {
    return HexFormat.of().formatHex(key);
  }

  private final class MemoryTable extends AbstractProxyManager<byte[]> {

    MemoryTable() {
      super(ClientSideConfig.getDefault().withClientClock(new ClockTimeMeter(clock)));
    }

    @Override
    protected synchronized <T> CommandResult<T> execute(byte[] key, Request<T> request) {
      storeCalls.incrementAndGet();
      if (down) {
        throw new IllegalStateException("store down");
      }
      MutableBucketEntry entry = new MutableBucketEntry(rows.get(id(key)));
      @Nullable Long now = request.getClientSideTime();
      CommandResult<T> result =
          request.getCommand().execute(entry, now == null ? 0L : now.longValue());
      if (entry.isStateModified()) {
        rows.put(id(key), entry.getStateBytes(request.getBackwardCompatibilityVersion()));
      }
      return result;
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
}
