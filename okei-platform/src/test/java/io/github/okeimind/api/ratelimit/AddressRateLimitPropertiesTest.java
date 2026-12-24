package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.PublicRouteClass;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
  }

  @Test
  void eachPublicRouteClassHasItsProperties() {
    AddressRateLimitProperties bound =
        bound(
            Map.of(
                "okei.ratelimit.public-routes.validate-by-file.per-minute", "7",
                "okei.ratelimit.public-routes.validate-by-file.local-max-keys", "50",
                "okei.ratelimit.public-routes.sign.local-max-keys", "9"));

    assertThat(bound.policyOf(PublicRouteClass.VALIDATE_BY_FILE)).isEqualTo(new PerMinutePolicy(7));
    assertThat(bound.localMaxKeysOf(PublicRouteClass.VALIDATE_BY_FILE)).isEqualTo(50);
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

  static AddressRateLimitProperties bound(Map<String, String> properties) {
    return new Binder(new MapConfigurationPropertySource(properties))
        .bindOrCreate("okei.ratelimit", AddressRateLimitProperties.class);
  }
}
