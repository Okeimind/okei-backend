package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ratelimit.BucketClass.WhenFull;
import java.net.InetAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * O teto de linhas novas de cada família de endereço, com o balde local decidindo: sem lugar, o
 * IPv4 novo vai ao destino da classe, e o IPv6 novo, ao balde do bloco dele; o endereço novo da
 * outra família tem o próprio balde.
 */
class AddressLimiterTest {

  private static final int PER_MINUTE = 5;

  private final TestLimiters limiters = new TestLimiters();

  @AfterEach
  void close() {
    limiters.close();
  }

  @ParameterizedTest
  @EnumSource(
      names = {
        "PUBLIC_TOKEN_OTP",
        "PUBLIC_SIGN",
        "PUBLIC_VALIDATOR_CODE",
        "PUBLIC_VALIDATOR_FILE",
        "AUTH_FAILURE_IP"
      })
  void exhaustedFamilyDoesNotTouchANewAddressOfTheOther(BucketClass bucketClass) {
    AddressLimiter noIpv6 = limiter(bucketClass, new AddressAdmission(key -> true, key -> false));
    AddressLimiter noIpv4 = limiter(bucketClass, new AddressAdmission(key -> false, key -> true));

    // Sem lugar, nenhum endereço novo tem um balde só dele. As redes IPv6 são do mesmo bloco.
    RateLimitDecision ipv6 = null;
    RateLimitDecision ipv4 = null;
    for (int i = 0; i < PER_MINUTE * 2; i++) {
      ipv6 = consume(noIpv6, "2001:db8:1:" + i + "::1");
      ipv4 = consume(noIpv4, "198.51.100." + i);
    }
    Class<? extends RateLimitDecision> withoutRoom =
        bucketClass.whenFull() == WhenFull.OVERFLOW
            ? RateLimitDecision.Limited.class
            : RateLimitDecision.Unlimited.class;
    assertThat(ipv6).isInstanceOf(RateLimitDecision.Limited.class);
    assertThat(ipv4).isInstanceOf(withoutRoom);

    assertOwnBucket(noIpv6, "203.0.113.7");
    // O mapeado é o IPv4, com o balde que ele acabou de gastar.
    assertThat(consume(noIpv6, "::ffff:203.0.113.7")).isInstanceOf(RateLimitDecision.Limited.class);
    assertOwnBucket(noIpv4, "2001:db8:2:1::1");
  }

  /** O endereço gasta do próprio balde: a capacidade inteira passa, e a seguinte não. */
  private void assertOwnBucket(AddressLimiter limiter, String address) {
    for (int i = 0; i < PER_MINUTE; i++) {
      assertThat(consume(limiter, address))
          .as("request %d", i + 1)
          .isInstanceOf(RateLimitDecision.Allowed.class);
    }
    assertThat(consume(limiter, address)).isInstanceOf(RateLimitDecision.Limited.class);
  }

  private AddressLimiter limiter(BucketClass bucketClass, AddressAdmission admission) {
    return new AddressLimiter(
        limiters.keys,
        bucketClass,
        new PerMinutePolicy(PER_MINUTE),
        limiters.limiters.of(bucketClass, 1_000),
        admission,
        limiters.prefixes(bucketClass, new PerMinutePolicy(PER_MINUTE)));
  }

  private static RateLimitDecision consume(AddressLimiter limiter, String address) {
    return limiter.consume(
        ClientAddress.of(InetAddress.ofLiteral(address), 64), limiter.deadline());
  }
}
