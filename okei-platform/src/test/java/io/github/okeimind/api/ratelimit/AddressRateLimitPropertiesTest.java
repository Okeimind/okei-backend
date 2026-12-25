package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.api.ratelimit.AddressRateLimitProperties.IpFailures;
import io.github.okeimind.api.ratelimit.AddressRateLimitProperties.KeyIdFailures;
import io.github.okeimind.api.ratelimit.AddressRateLimitProperties.NewBucketsPerMinute;
import io.github.okeimind.shared.PublicRouteClass;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** Valores padrão e propriedades de {@code okei.ratelimit}. */
class AddressRateLimitPropertiesTest {

  @ParameterizedTest
  @CsvSource({"TOKEN_AND_OTP, 30", "SIGN, 30", "VALIDATE_BY_CODE, 20", "VALIDATE_BY_FILE, 5"})
  void eachPublicRouteClassHasItsDefault(PublicRouteClass routeClass, long perMinute) {
    AddressRateLimitProperties defaults = bound(Map.of());

    assertThat(defaults.policyOf(routeClass)).isEqualTo(new PerMinutePolicy(perMinute));
    assertThat(defaults.localMaxKeysOf(routeClass)).isEqualTo(100_000);
    assertThat(defaults.maxNewBucketsPerMinuteOf(routeClass))
        .isEqualTo(new NewBucketsPerMinute(1_000, 1_000));
    assertThat(defaults.prefixBucketMaxKeysOf(routeClass)).isEqualTo(10_000);
    assertThat(defaults.prefixBucketFactor()).isEqualTo(16);
  }

  @Test
  void eachPublicRouteClassHasItsProperties() {
    AddressRateLimitProperties bound =
        bound(
            Map.of(
                "okei.ratelimit.public-routes.validate-by-file.per-minute", "7",
                "okei.ratelimit.public-routes.validate-by-file.local-max-keys", "50",
                "okei.ratelimit.public-routes.validate-by-file.max-new-buckets-per-minute.ipv4",
                    "3",
                "okei.ratelimit.public-routes.validate-by-file.max-new-buckets-per-minute.ipv6",
                    "4",
                "okei.ratelimit.public-routes.validate-by-file.prefix-bucket-max-keys", "6",
                "okei.ratelimit.prefix-bucket-factor", "8",
                "okei.ratelimit.public-routes.sign.local-max-keys", "9"));

    assertThat(bound.prefixBucketFactor()).isEqualTo(8);
    assertThat(bound.prefixBucketMaxKeysOf(PublicRouteClass.VALIDATE_BY_FILE)).isEqualTo(6);
    assertThat(bound.prefixBucketMaxKeysOf(PublicRouteClass.SIGN)).isEqualTo(10_000);

    assertThat(bound.policyOf(PublicRouteClass.VALIDATE_BY_FILE)).isEqualTo(new PerMinutePolicy(7));
    assertThat(bound.localMaxKeysOf(PublicRouteClass.VALIDATE_BY_FILE)).isEqualTo(50);
    assertThat(bound.maxNewBucketsPerMinuteOf(PublicRouteClass.VALIDATE_BY_FILE))
        .isEqualTo(new NewBucketsPerMinute(3, 4));
    assertThat(bound.maxNewBucketsPerMinuteOf(PublicRouteClass.SIGN))
        .isEqualTo(new NewBucketsPerMinute(1_000, 1_000));
    // Declarar só o teto não muda o valor por minuto da classe.
    assertThat(bound.policyOf(PublicRouteClass.SIGN)).isEqualTo(new PerMinutePolicy(30));
    assertThat(bound.localMaxKeysOf(PublicRouteClass.SIGN)).isEqualTo(9);
    assertThat(bound.localMaxKeysOf(PublicRouteClass.TOKEN_AND_OTP)).isEqualTo(100_000);
  }

  @Test
  void valueBelowOnePerMinuteIsRefused() {
    AddressRateLimitProperties bound =
        bound(Map.of("okei.ratelimit.public-routes.sign.per-minute", "0"));

    assertThatThrownBy(() -> bound.policyOf(PublicRouteClass.SIGN))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("rate limit per minute must be at least 1");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "public-routes.sign.max-new-buckets-per-minute.ipv4",
        "public-routes.sign.max-new-buckets-per-minute.ipv6",
        "auth-failures.per-ip.max-new-buckets-per-minute.ipv4",
        "auth-failures.per-ip.max-new-buckets-per-minute.ipv6",
        "auth-failures.per-key-id.max-new-buckets-per-minute"
      })
  void classWithoutRoomForANewBucketIsRefused(String name) {
    String property = "okei.ratelimit." + name;

    assertThatThrownBy(() -> bound(Map.of(property, "0")))
        .rootCause()
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(
            name.substring(name.indexOf(".max-new-buckets-per-minute")) + " must be at least 1");
    assertThat(bound(Map.of(property, "1"))).isNotNull();
  }

  @Test
  void authenticationFailuresHaveTheirDefaults() {
    AddressRateLimitProperties.AuthFailures failures = bound(Map.of()).authFailures();

    assertThat(failures.perIp())
        .isEqualTo(new IpFailures(30, 100_000, new NewBucketsPerMinute(1_000, 1_000), 10_000));
    assertThat(failures.perKeyId()).isEqualTo(new KeyIdFailures(30, 100_000, 100_000, 1_000));
  }

  @Test
  void authenticationFailuresHaveTheirProperties() {
    AddressRateLimitProperties.AuthFailures failures =
        bound(
                Map.of(
                    "okei.ratelimit.auth-failures.per-ip.per-minute", "11",
                    "okei.ratelimit.auth-failures.per-ip.local-max-keys", "12",
                    "okei.ratelimit.auth-failures.per-ip.max-new-buckets-per-minute.ipv4", "16",
                    "okei.ratelimit.auth-failures.per-ip.max-new-buckets-per-minute.ipv6", "18",
                    "okei.ratelimit.auth-failures.per-ip.prefix-bucket-max-keys", "19",
                    "okei.ratelimit.auth-failures.per-key-id.per-minute", "13",
                    "okei.ratelimit.auth-failures.per-key-id.local-max-keys", "14",
                    "okei.ratelimit.auth-failures.per-key-id.max-buckets", "15",
                    "okei.ratelimit.auth-failures.per-key-id.max-new-buckets-per-minute", "17"))
            .authFailures();

    assertThat(failures.perIp())
        .isEqualTo(new IpFailures(11, 12, new NewBucketsPerMinute(16, 18), 19));
    assertThat(failures.perKeyId()).isEqualTo(new KeyIdFailures(13, 14, 15, 17));
  }

  /** Os padrões, com as faixas e o prefixo dados. */
  static AddressRateLimitProperties with(List<String> trustedProxies, int ipv6Prefix) {
    return new AddressRateLimitProperties(
        trustedProxies, ipv6Prefix, 16, Map.of(), bound(Map.of()).authFailures());
  }

  static AddressRateLimitProperties bound(Map<String, String> properties) {
    return new Binder(new MapConfigurationPropertySource(properties))
        .bindOrCreate("okei.ratelimit", AddressRateLimitProperties.class);
  }
}
