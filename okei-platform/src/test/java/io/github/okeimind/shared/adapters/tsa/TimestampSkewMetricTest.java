package io.github.okeimind.shared.adapters.tsa;

import static io.github.okeimind.shared.TimestampEnvironment.PRODUCTION;
import static io.github.okeimind.shared.TimestampEnvironment.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.devtools.DevPkiHttpServer;
import io.github.okeimind.devtools.DevTsa;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.shared.InvalidTimestampException;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TimestampException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Métrica de desvio de relógio e contadores de pedidos. O {@code DevTsa} carimba com o relógio do
 * teste deslocado; o desvio publicado é o {@code genTime} menos o relógio da porta.
 */
class TimestampSkewMetricTest {

  /** Uma hora depois do início da validade dos certificados, para o desvio negativo caber nela. */
  private static final MutableClock CLOCK =
      new MutableClock(TsaTestPki.START.plus(Duration.ofHours(1)), ZoneOffset.UTC);

  private static TsaTestPki fixtures;
  private DevPkiHttpServer server;
  private TsaTimestampAdapter port;
  private PortBuilder builder;

  @BeforeAll
  static void pki() {
    fixtures = TsaTestPki.get();
  }

  @AfterEach
  void stop() {
    if (port != null) {
      port.close();
    }
    if (server != null) {
      server.close();
    }
  }

  @ParameterizedTest
  @CsvSource({"3, 3.0", "-5, -5.0", "0, 0.0", "300, 300.0", "-300, -300.0"})
  void acceptedTimestampPublishesTheSkew(long offsetSeconds, double expected) throws Exception {
    startDevTsaShiftedBy(Duration.ofSeconds(offsetSeconds));

    port.timestamp(PRODUCTION, "SHA-256", TimestampAttackIT.digest("desvio"));

    assertThat(skew("production", "ok")).isEqualTo(expected);
    assertThat(requests("production", "ok", "none")).isEqualTo(1.0);
  }

  @ParameterizedTest
  @CsvSource({"360, 360.0", "-360, -360.0", "301, 301.0"})
  void timestampBeyondTheToleranceIsRefusedAndTheSkewIsStillPublished(
      long offsetSeconds, double expected) throws Exception {
    startDevTsaShiftedBy(Duration.ofSeconds(offsetSeconds));

    assertThatThrownBy(() -> port.timestamp(PRODUCTION, "SHA-256", TimestampAttackIT.digest("x")))
        .isInstanceOfSatisfying(
            InvalidTimestampException.class,
            e -> assertThat(e.kind()).isEqualTo(InvalidTimestampException.Reason.SKEW_EXCEEDED));

    assertThat(skew("production", "invalid")).isEqualTo(expected);
    assertThat(requests("production", "invalid", "skew_exceeded")).isEqualTo(1.0);
  }

  @Test
  void toleranceIsConfigurable() throws Exception {
    startDevTsaShiftedBy(Duration.ofSeconds(90), Duration.ofMinutes(1));

    assertThatThrownBy(() -> port.timestamp(PRODUCTION, "SHA-256", TimestampAttackIT.digest("x")))
        .isInstanceOf(InvalidTimestampException.class);
    assertThat(skew("production", "invalid")).isEqualTo(90.0);
  }

  @Test
  void timestampFromAnUntrustedTsaCountsAsInvalidWithoutPublishingItsSkew() throws Exception {
    TestPki other = fixtures.other;
    DevTsa foreign =
        new DevTsa(
            other.tsa(), other.chainOf(other.tsa()), Clock.offset(CLOCK, Duration.ofHours(5)));
    server = DevPkiHttpServer.startTsa(0, foreign);
    builder =
        PortBuilder.with(CLOCK).production(server.tsaUri(), fixtures.anchorOf(fixtures.production));
    port = builder.build();

    assertThatThrownBy(() -> port.timestamp(PRODUCTION, "SHA-256", TimestampAttackIT.digest("x")))
        .isInstanceOf(InvalidTimestampException.class);

    assertThat(requests("production", "invalid", "untrusted_tsa")).isEqualTo(1.0);
    assertThat(builder.registry().find(TsaMetrics.SKEW).gauges()).isEmpty();
  }

  @Test
  void eachOutcomeIsCountedWithOnlyTheClosedLabels() throws Exception {
    startDevTsaShiftedBy(Duration.ZERO);
    port.timestamp(PRODUCTION, "SHA-256", TimestampAttackIT.digest("ok"));
    assertThatThrownBy(() -> port.timestamp(SANDBOX, "SHA-256", new byte[32]))
        .isInstanceOf(TimestampException.class);
    assertThatThrownBy(() -> port.timestamp(PRODUCTION, "SHA-1", new byte[20]))
        .isInstanceOf(TimestampException.class);
    server.close();
    server = null;
    assertThatThrownBy(() -> port.timestamp(PRODUCTION, "SHA-256", new byte[32]))
        .isInstanceOf(TimestampException.class);

    assertThat(requests("production", "ok", "none")).isEqualTo(1.0);
    assertThat(requests("sandbox", "not_configured", "none")).isEqualTo(1.0);
    assertThat(requests("production", "rejected", "none")).isEqualTo(1.0);
    assertThat(requests("production", "unavailable", "none")).isEqualTo(1.0);

    Map<String, Set<String>> tagKeys =
        builder.registry().getMeters().stream()
            .filter(meter -> meter.getId().getName().startsWith("okei.tsa"))
            .collect(
                Collectors.groupingBy(
                    meter -> meter.getId().getName(),
                    Collectors.flatMapping(
                        meter -> meter.getId().getTags().stream().map(Tag::getKey),
                        Collectors.toSet())));
    assertThat(tagKeys)
        .containsEntry(TsaMetrics.SKEW, Set.of("environment", "outcome"))
        .containsEntry(TsaMetrics.REQUESTS, Set.of("environment", "outcome", "reason"));
    List<String> values =
        builder.registry().getMeters().stream()
            .map(Meter::getId)
            .flatMap(id -> id.getTags().stream())
            .map(Tag::getValue)
            .toList();
    assertThat(values).allMatch(value -> value.matches("[a-z_]+"));
  }

  private void startDevTsaShiftedBy(Duration offset) throws Exception {
    startDevTsaShiftedBy(offset, Duration.ofMinutes(5));
  }

  private void startDevTsaShiftedBy(Duration offset, Duration maxSkew) throws Exception {
    TestPki pki = fixtures.production;
    DevTsa tsa = new DevTsa(pki.tsa(), pki.chainOf(pki.tsa()), Clock.offset(CLOCK, offset));
    server = DevPkiHttpServer.startTsa(0, tsa);
    builder =
        PortBuilder.with(CLOCK)
            .production(server.tsaUri(), fixtures.anchorOf(pki))
            .maxSkew(maxSkew)
            .connectTimeout(Duration.ofMillis(500))
            .readTimeout(Duration.ofSeconds(2));
    port = builder.build();
  }

  private double skew(String environment, String outcome) {
    Gauge gauge =
        builder
            .registry()
            .find(TsaMetrics.SKEW)
            .tag("environment", environment)
            .tag("outcome", outcome)
            .gauge();
    assertThat(gauge).as("gauge %s/%s", environment, outcome).isNotNull();
    return gauge.value();
  }

  private double requests(String environment, String outcome, String reason) {
    Counter counter =
        builder
            .registry()
            .find(TsaMetrics.REQUESTS)
            .tag("environment", environment)
            .tag("outcome", outcome)
            .tag("reason", reason)
            .counter();
    return counter == null ? 0.0 : counter.count();
  }
}
