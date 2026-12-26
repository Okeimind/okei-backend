package io.github.okeimind.api.ratelimit;

import io.github.bucket4j.distributed.proxy.AbstractProxyManager;
import io.github.bucket4j.distributed.proxy.ClientSideConfig;
import io.github.bucket4j.distributed.remote.CommandResult;
import io.github.bucket4j.distributed.remote.Request;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository.ClockTimeMeter;
import io.github.okeimind.api.internal.ratelimit.KeyCoalescer;
import io.github.okeimind.shared.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;

/**
 * Limitadores de teste sobre um armazenamento que falha sempre: quem decide é o balde local de cada
 * classe, sem banco e com o relógio simulado.
 */
final class TestLimiters implements AutoCloseable {

  final MutableClock clock =
      new MutableClock(Instant.parse("2026-12-23T10:00:00Z"), ZoneOffset.UTC);
  final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  final BucketKeys keys = new BucketKeys(randomBytes());
  final ClassLimiters limiters;

  private final KeyCoalescer coalescer =
      new KeyCoalescer(new BucketStateRepository(new Down()), 4, 1_000);

  TestLimiters() {
    LimiterStore store =
        new LimiterStore(coalescer, null, Duration.ofSeconds(10), coalescer::close);
    limiters = new ClassLimiters(store, new RateLimitSignals(registry), new ClockTimeMeter(clock));
  }

  /** Os baldes por bloco de uma classe, com a política dela sem fator. */
  PrefixBuckets prefixes(BucketClass bucketClass, PerMinutePolicy policy) {
    return limiters.prefixes(keys, bucketClass, policy, 1_000);
  }

  static byte[] randomBytes() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    return bytes;
  }

  @Override
  public void close() {
    coalescer.close();
  }

  private static final class Down extends AbstractProxyManager<byte[]> {

    Down() {
      super(ClientSideConfig.getDefault());
    }

    @Override
    protected <T> CommandResult<T> execute(byte[] key, Request<T> request) {
      throw new IllegalStateException("store down");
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
