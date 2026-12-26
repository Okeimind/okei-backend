package io.github.okeimind.shared;

import static io.github.okeimind.shared.HttpCalls.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.TestRoutesSecurity;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Datas saem em UTC com {@code Z}, mesmo com o {@link Clock} ou a JVM em outra zona. O relógio do
 * contexto é trocado por um relógio fixo na zona de São Paulo.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import({
  KernelTestController.class,
  TestRoutesSecurity.class,
  DateTimeSerializationTest.SaoPauloClock.class
})
class DateTimeSerializationTest {

  private static final ZoneId SAO_PAULO = ZoneId.of("America/Sao_Paulo");
  private static final Instant INSTANT = Instant.parse("2026-12-11T13:15:30Z");
  private static final String EXPECTED = "2026-12-11T13:15:30Z";

  @TestConfiguration(proxyBeanMethods = false)
  static class SaoPauloClock {
    @Bean
    @Primary
    Clock saoPauloClock() {
      return Clock.fixed(INSTANT, SAO_PAULO);
    }
  }

  @LocalServerPort private int port;

  @Autowired private JsonMapper jsonMapper;

  @Autowired private Clock clock;

  @Test
  void simulatedClockIsInSaoPaulo() {
    assertThat(OffsetDateTime.now(clock).getOffset().getId()).isEqualTo("-03:00");
  }

  @Test
  void apiWritesEveryInstantTypeInUtcWithZ() {
    HttpResponse<String> response = new HttpCalls(port).get("/test/kernel/time");

    assertThat(response.statusCode()).isEqualTo(200);
    JsonNode body = json(response);
    assertThat(body.get("instant").asString()).isEqualTo(EXPECTED);
    assertThat(body.get("offset").asString()).isEqualTo(EXPECTED);
    assertThat(body.get("zoned").asString()).isEqualTo(EXPECTED);
    assertThat(body.get("date").asString()).isEqualTo(EXPECTED);
  }

  @Test
  void dateWithoutOffsetIsNeverWritten() {
    HttpResponse<String> response = new HttpCalls(port).get("/test/kernel/local-time");

    assertThat(response.statusCode()).isEqualTo(500);
    assertThat(response.body()).doesNotContain("2026-12-11T10:15:30");
  }

  @Test
  void contextMapperWritesOffsetValuesInUtc() {
    OffsetDateTime offset = OffsetDateTime.now(clock);
    ZonedDateTime zoned = ZonedDateTime.now(clock);

    assertThat(jsonMapper.writeValueAsString(offset)).isEqualTo('"' + EXPECTED + '"');
    assertThat(jsonMapper.writeValueAsString(zoned)).isEqualTo('"' + EXPECTED + '"');
  }

  @Test
  void fractionOfSecondIsKept() {
    Instant withMillis = Instant.parse("2026-12-11T13:15:30.120Z");

    assertThat(jsonMapper.writeValueAsString(withMillis.atZone(SAO_PAULO)))
        .isEqualTo("\"2026-12-11T13:15:30.120Z\"");
  }

  @Test
  void outputIgnoresTheDefaultZoneOfTheJvm() {
    TimeZone original = TimeZone.getDefault();
    try {
      TimeZone.setDefault(TimeZone.getTimeZone(SAO_PAULO));
      JsonMapper.Builder builder = JsonMapper.builder();
      new SharedConfiguration().utcDateTimeCustomizer().customize(builder);
      JsonMapper mapper = builder.build();
      Clock systemZoneClock = Clock.fixed(INSTANT, ZoneId.systemDefault());

      String json =
          mapper.writeValueAsString(
              Map.of(
                  "offset", OffsetDateTime.now(systemZoneClock),
                  "zoned", ZonedDateTime.now(systemZoneClock),
                  "date", Date.from(INSTANT)));

      assertThat(ZoneId.systemDefault()).isEqualTo(SAO_PAULO);
      assertThat(mapper.readTree(json).properties())
          .allSatisfy(entry -> assertThat(entry.getValue().asString()).isEqualTo(EXPECTED));
      assertThat(jsonMapper.writeValueAsString(OffsetDateTime.now(systemZoneClock)))
          .isEqualTo('"' + EXPECTED + '"');
    } finally {
      TimeZone.setDefault(original);
    }
  }

  @Test
  void dateKeysOfAMapAreWrittenInUtcWithZ() {
    withJvmInSaoPaulo(mapper -> {
      for (JsonMapper each : List.of(mapper, jsonMapper)) {
        String offsetKeys = each.writeValueAsString(Map.of(OffsetDateTime.now(clock), "v"));
        String zonedKeys = each.writeValueAsString(Map.of(ZonedDateTime.now(clock), "v"));

        assertThat(offsetKeys).isEqualTo("{\"" + EXPECTED + "\":\"v\"}");
        assertThat(zonedKeys).isEqualTo("{\"" + EXPECTED + "\":\"v\"}");
      }
    });
  }

  @Test
  void dateKeyKeepsTheFractionOfSecond() {
    ZonedDateTime withMillis = Instant.parse("2026-12-11T13:15:30.120Z").atZone(SAO_PAULO);

    assertThat(jsonMapper.writeValueAsString(Map.of(withMillis.toOffsetDateTime(), "v")))
        .isEqualTo("{\"2026-12-11T13:15:30.120Z\":\"v\"}");
  }

  @Test
  void offsetTimeIsWrittenInUtcWithZ() {
    withJvmInSaoPaulo(mapper -> {
      for (JsonMapper each : List.of(mapper, jsonMapper)) {
        OffsetTime time = OffsetTime.now(clock);

        assertThat(time.getOffset().getId()).isEqualTo("-03:00");
        assertThat(each.writeValueAsString(time)).isEqualTo("\"13:15:30Z\"");
        assertThat(each.writeValueAsString(time.plusNanos(120_000_000)))
            .isEqualTo("\"13:15:30.120Z\"");
        assertThat(each.writeValueAsString(Map.of(time, "v"))).isEqualTo("{\"13:15:30Z\":\"v\"}");
      }
    });
  }

  @Test
  void localDateTimeIsRejectedByTheMapper() {
    assertThatThrownBy(() -> jsonMapper.writeValueAsString(LocalDateTime.now(clock)))
        .isInstanceOf(DatabindException.class)
        .hasMessageContaining("LocalDateTime has no offset");
  }

  /** Relógios simulados em segundo inteiro, em {@code .500} e em microssegundos. */
  private static List<Clock> simulatedClocks() {
    return List.of(
        Clock.fixed(INSTANT, SAO_PAULO),
        Clock.fixed(INSTANT.plusMillis(500), SAO_PAULO),
        Clock.fixed(INSTANT.plusNanos(123_456_000), SAO_PAULO));
  }

  @Test
  void everyDateKeyIsWrittenLikeItsValue() {
    withJvmInSaoPaulo(mapper -> {
      for (JsonMapper each : List.of(mapper, jsonMapper)) {
        for (Clock simulated : simulatedClocks()) {
          List<Object> dates =
              List.of(
                  Instant.now(simulated),
                  OffsetDateTime.now(simulated),
                  ZonedDateTime.now(simulated),
                  OffsetTime.now(simulated),
                  new Date(simulated.millis()));
          for (Object date : dates) {
            String value = each.writeValueAsString(date);

            assertThat(each.writeValueAsString(Map.of(date, "v")))
                .as("%s key at %s", date.getClass().getSimpleName(), simulated.instant())
                .isEqualTo("{" + value + ":\"v\"}");
          }
        }
      }
    });
  }

  @Test
  void dateKeyHasTheFractionOnlyWhenItIsNotZero() {
    withJvmInSaoPaulo(mapper -> {
      for (JsonMapper each : List.of(mapper, jsonMapper)) {
        assertThat(each.writeValueAsString(Map.of(Date.from(INSTANT), "v")))
            .isEqualTo("{\"" + EXPECTED + "\":\"v\"}");
        assertThat(each.writeValueAsString(Map.of(Date.from(INSTANT.plusMillis(500)), "v")))
            .isEqualTo("{\"2026-12-11T13:15:30.500Z\":\"v\"}");
      }
    });
  }

  @Test
  void localDateTimeKeyIsRejectedLikeTheValue() {
    withJvmInSaoPaulo(mapper -> {
      for (JsonMapper each : List.of(mapper, jsonMapper)) {
        for (Clock simulated : simulatedClocks()) {
          LocalDateTime local = LocalDateTime.now(simulated);

          assertThatThrownBy(() -> each.writeValueAsString(Map.of(local, "v")))
              .isInstanceOf(DatabindException.class)
              .hasMessageContaining("LocalDateTime has no offset");
        }
      }
    });
  }

  @Test
  void localDateTimeKeyIsNeverWrittenByTheApi() {
    HttpResponse<String> response = new HttpCalls(port).get("/test/kernel/local-time-key");

    assertThat(response.statusCode()).isEqualTo(500);
    assertThat(json(response).path("error").path("code").asString()).isEqualTo("internal_error");
    assertThat(response.body()).doesNotContain("2026-12-11T10:15:30");
  }

  /** Roda com a JVM na zona de São Paulo e um mapper novo, montado com essa zona padrão. */
  private static void withJvmInSaoPaulo(Consumer<JsonMapper> check) {
    TimeZone original = TimeZone.getDefault();
    try {
      TimeZone.setDefault(TimeZone.getTimeZone(SAO_PAULO));
      JsonMapper.Builder builder = JsonMapper.builder();
      new SharedConfiguration().utcDateTimeCustomizer().customize(builder);
      assertThat(ZoneId.systemDefault()).isEqualTo(SAO_PAULO);
      check.accept(builder.build());
    } finally {
      TimeZone.setDefault(original);
    }
  }

  @Test
  void formatHelperWritesUtcWithZ() {
    assertThat(UtcDateTimeModule.format(INSTANT)).isEqualTo(EXPECTED);
  }
}
