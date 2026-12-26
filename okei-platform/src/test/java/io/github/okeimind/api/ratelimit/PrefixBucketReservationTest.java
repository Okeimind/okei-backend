package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.api.internal.ratelimit.BucketAdmission;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository.ClockTimeMeter;
import io.github.okeimind.api.internal.ratelimit.KeyCoalescer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * A ficha reservada do bloco quando o balde da rede não responde como esperado: com o prazo
 * estourado, quem decide é o balde local da rede, e só a requisição que ele aprova gasta do bloco;
 * com uma exceção, nada é gasto. Um banco lento não esvazia o bloco sozinho.
 */
class PrefixBucketReservationTest {

  private static final PerMinutePolicy NETWORK = new PerMinutePolicy(5);
  private static final PerMinutePolicy BLOCK = new PerMinutePolicy(20);

  private final TestLimiters limiters = new TestLimiters();
  private final PrefixBuckets block = limiters.prefixes(BucketClass.PUBLIC_SIGN, BLOCK);

  @AfterEach
  void close() {
    limiters.close();
  }

  @Test
  void aStoreThatNeverAnswersInTimeSpendsOnlyWhatPasses() {
    CountDownLatch release = new CountDownLatch(1);
    BucketAdmission stuck =
        key -> {
          try {
            release.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
          return true;
        };
    // O armazenamento nem é chamado: a única vaga fica com o primeiro comando.
    BucketStateRepository unused =
        BucketStateRepository.postgres(
            new DriverManagerDataSource(), limiters.clock, Duration.ofSeconds(1));
    try (KeyCoalescer coalescer = new KeyCoalescer(unused, 1, 1_000)) {
      ClassLimiters slow =
          new ClassLimiters(
              new LimiterStore(coalescer, null, Duration.ofMillis(20), () -> {}),
              new RateLimitSignals(limiters.registry),
              new ClockTimeMeter(limiters.clock));
      AddressLimiter limiter = limiter(slow, new AddressAdmission(stuck, stuck));

      assertThat(passed(limiter, "2001:db8:1:1::1", 40)).isEqualTo(5);
      assertThat(passed(limiter, "2001:db8:1:2::1", 40)).isEqualTo(5);

      assertThat(failures("unavailable")).isPositive();
      assertThat(failures("saturated")).isPositive();
      assertThat(left()).isEqualTo(20 - 10);
      release.countDown();
    }
  }

  @Test
  void anExceptionGivesTheTokenBack() {
    SimpleMeterRegistry broken =
        new SimpleMeterRegistry() {
          @Override
          protected Counter newCounter(Meter.Id id) {
            throw new IllegalStateException("registry down");
          }
        };
    BucketStateRepository unused =
        BucketStateRepository.postgres(
            new DriverManagerDataSource(), limiters.clock, Duration.ofSeconds(1));
    try (KeyCoalescer coalescer = new KeyCoalescer(unused, 1, 1_000)) {
      ClassLimiters throwing =
          new ClassLimiters(
              new LimiterStore(coalescer, null, Duration.ofSeconds(10), () -> {}),
              new RateLimitSignals(broken),
              new ClockTimeMeter(limiters.clock));
      BucketAdmission failing =
          key -> {
            throw new IllegalStateException("store down");
          };
      AddressLimiter limiter = limiter(throwing, new AddressAdmission(failing, failing));

      for (int i = 0; i < 30; i++) {
        assertThatThrownBy(() -> consume(limiter, "2001:db8:1:1::1")).hasMessage("registry down");
      }
      assertThat(left()).isEqualTo(20);
    }
  }

  private AddressLimiter limiter(ClassLimiters classes, AddressAdmission admission) {
    return new AddressLimiter(
        limiters.keys,
        BucketClass.PUBLIC_SIGN,
        NETWORK,
        classes.of(BucketClass.PUBLIC_SIGN, 1_000),
        admission,
        block);
  }

  private static int passed(AddressLimiter limiter, String address, int requests) {
    int passed = 0;
    for (int i = 0; i < requests; i++) {
      passed += consume(limiter, address) instanceof RateLimitDecision.Allowed ? 1 : 0;
    }
    return passed;
  }

  private static RateLimitDecision consume(AddressLimiter limiter, String address) {
    return limiter.consume(
        ClientAddress.of(InetAddress.ofLiteral(address), 64), limiter.deadline());
  }

  /** O que resta no bloco, contado por redes novas com um armazenamento que falha na hora. */
  private int left() {
    AddressLimiter limiter = limiter(limiters.limiters, AddressAdmission.ANY);
    int passed = 0;
    for (int i = 0; i < 30; i++) {
      passed += passed(limiter, "2001:db8:1:" + Integer.toHexString(0x100 + i) + "::1", 1);
    }
    return passed;
  }

  private double failures(String result) {
    Counter counter =
        limiters
            .registry
            .find(RateLimitSignals.STORE_FAILURE_METRIC)
            .tags("bucket", "public_sign", "result", result)
            .counter();
    return counter == null ? 0 : counter.count();
  }
}
