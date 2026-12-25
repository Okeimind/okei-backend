package io.github.okeimind.api.ratelimit;

import static io.github.okeimind.api.ratelimit.MemoryLimiters.network;
import static io.github.okeimind.api.ratelimit.MemoryLimiters.perMinute;
import static io.github.okeimind.api.ratelimit.MemoryLimiters.property;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.Tag;
import java.net.InetAddress;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;
import org.slf4j.LoggerFactory;

/**
 * As decisões do balde por bloco e a contagem de redes na métrica, e nada do endereço no que a
 * aplicação escreve. O bloco vem sorteado e é procurado, em texto e em hexadecimal, em cada linha
 * de log com o nível todo aberto, em cada métrica e no {@code toString} dos limitadores.
 */
class PrefixBucketMetricsTest {

  private static final int FACTOR = 2;

  /** Leva o bloco a 60 redes ou mais: perto de 16, a contagem estimada poderia ficar abaixo. */
  private static final int REFUSED = 50;

  private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
  private final Logger product = (Logger) LoggerFactory.getLogger("io.github.okeimind");
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

  @BeforeEach
  void openTheLog() {
    product.setLevel(Level.ALL);
    logs.start();
    root.addAppender(logs);
  }

  @AfterEach
  void restoreTheLog() {
    root.detachAppender(logs);
    product.setLevel(null);
  }

  @ParameterizedTest
  @FieldSource("io.github.okeimind.api.ratelimit.MemoryLimiters#BY_ADDRESS")
  void eachDecisionCountsOnceAndNothingTellsTheAddress(BucketClass bucketClass) {
    byte[] random = new byte[4];
    new SecureRandom().nextBytes(random);
    random[0] |= (byte) 0x80;
    random[2] |= (byte) 0x80;
    HexFormat hex = HexFormat.of();
    String canary = hex.formatHex(random, 0, 2) + ":" + hex.formatHex(random, 2, 4);
    String block = "2001:" + canary;
    int quota = FACTOR * perMinute(bucketClass);
    try (MemoryLimiters limiters =
        new MemoryLimiters(
            Map.of(
                "okei.ratelimit.prefix-bucket-factor",
                "" + FACTOR,
                property(bucketClass, "max-new-buckets-per-minute.ipv6"),
                "1",
                property(bucketClass, "prefix-bucket-max-keys"),
                "2"))) {
      limiters.consume(bucketClass, network("2001:db8:1", 0));

      assertThat(limiters.passed(bucketClass, block, quota + REFUSED)).isEqualTo(quota);
      for (int i = 0; i < 9; i++) {
        limiters.consume(bucketClass, network("2001:db8:2", i));
      }

      assertThat(limiters.decisions(bucketClass, "prefix_bucket")).isEqualTo(quota);
      assertThat(limiters.decisions(bucketClass, "prefix_refused")).isEqualTo(REFUSED);
      assertThat(limiters.decisions(bucketClass, "prefix_full")).isEqualTo(9);
      assertThat(limiters.decisions(bucketClass, "local_full")).isZero();

      // Três blocos; só o do ataque passa de 16 redes, e nenhum chega a 256.
      assertThat(limiters.blocksWithAtLeast(bucketClass, 1)).isEqualTo(3);
      assertThat(limiters.blocksWithAtLeast(bucketClass, 4)).isEqualTo(2);
      assertThat(limiters.blocksWithAtLeast(bucketClass, 16)).isEqualTo(1);
      assertThat(limiters.blocksWithAtLeast(bucketClass, 256)).isZero();

      List<String> written = new ArrayList<>();
      logs.list.forEach(event -> {
        written.add(event.getFormattedMessage());
        written.add(Arrays.toString(event.getArgumentArray()));
        written.add(String.valueOf(event.getThrowableProxy()));
      });
      limiters.registry.getMeters().forEach(meter -> written.add(meter.getId().toString()));
      ClientAddress address = ClientAddress.of(InetAddress.ofLiteral(network(block, 0)), 64);
      written.add(address.withPrefix(PrefixBuckets.PREFIX_BITS).toString());
      written.add(limiters.toStrings());
      assertThat(written)
          .noneMatch(line -> line.contains(canary))
          .noneMatch(line -> line.contains(canary.replace(":", "")));
      assertThat(limiters.registry.getMeters())
          .filteredOn(meter -> meter.getId().getName().equals("okei.ratelimit.decision"))
          .hasSize(3)
          .allSatisfy(meter ->
              assertThat(meter.getId().getTags())
                  .extracting(Tag::getKey)
                  .containsExactlyInAnyOrder("bucket", "result"));
    }
  }
}
