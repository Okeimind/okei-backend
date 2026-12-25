package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.util.unit.DataSize;

/** Cada propriedade da porta: obrigatória fora do modo local, e a faixa dela. */
class PdfLimitsConfigTest {

  private static MockEnvironment complete() {
    MockEnvironment environment = new MockEnvironment();
    TestPdfGate.register(environment::setProperty);
    return environment;
  }

  private static PdfGateSettings read(MockEnvironment environment) {
    return PdfGateSettings.from(environment, "api", false);
  }

  static Stream<Arguments> accepted() {
    return Stream.of(
        Arguments.of(PdfGateSettings.MAX_MEMORY, "16MB"),
        Arguments.of(PdfGateSettings.MAX_MEMORY, "160MB"),
        Arguments.of(PdfGateSettings.MAX_VALUES, "10000"),
        Arguments.of(PdfGateSettings.MAX_VALUES, "10000000"),
        Arguments.of(PdfGateSettings.NAME_VOLUME, "1MB"),
        Arguments.of(PdfGateSettings.NAME_VOLUME, "64MB"),
        Arguments.of(PdfGateSettings.LONGEST_WAIT, "1ms"),
        Arguments.of(PdfGateSettings.LONGEST_WAIT, "5s"),
        Arguments.of(PdfGateSettings.OPEN_DOCUMENTS, "1"),
        Arguments.of(PdfGateSettings.RESERVED_HEAP, "1MB"));
  }

  @ParameterizedTest(name = "{0} = {1}")
  @MethodSource("accepted")
  void theEdgesOfTheRangeAreAccepted(String property, String value) {
    MockEnvironment environment = complete();
    environment.setProperty(property, value);
    assertThat(read(environment)).isNotNull();
  }

  static Stream<Arguments> refused() {
    return Stream.of(
            Arguments.of(PdfGateSettings.MAX_MEMORY, new String[] {"15MB", "161MB"}, "16MB"),
            Arguments.of(PdfGateSettings.MAX_VALUES, new String[] {"9999", "10000001"}, "10000"),
            Arguments.of(PdfGateSettings.NAME_VOLUME, new String[] {"1023KB", "65MB"}, "1MB"),
            Arguments.of(PdfGateSettings.LONGEST_WAIT, new String[] {"0s", "5001ms"}, "5s"),
            Arguments.of(PdfGateSettings.OPEN_DOCUMENTS, new String[] {"2147483648"}, "positive"),
            Arguments.of(PdfGateSettings.RESERVED_HEAP, new String[] {"1023KB", "1025GB"}, "1MB"))
        .flatMap(row -> {
          Object[] values = row.get();
          return Stream.concat(
                  Stream.of((String[]) values[1]),
                  Stream.of("0", "-3", "a-secret-text", " ", "99999999999999999999"))
              .map(value -> Arguments.of(values[0], value, values[2]));
        });
  }

  @ParameterizedTest(name = "{0} = {1}")
  @MethodSource("refused")
  void outOfRangeRefusesNamingThePropertyAndTheRange(String property, String value, String range) {
    MockEnvironment environment = complete();
    environment.setProperty(property, value);
    assertThatIllegalStateException()
        .isThrownBy(() -> read(environment))
        .withMessageStartingWith("Refusing to start: " + property + " ")
        .withMessageContaining(range)
        .withNoCause()
        .satisfies(e -> assertThat(e.getMessage()).doesNotContain("a-secret-text"));
  }

  @Test
  void everyPropertyIsRequiredOutsideTheLocalMode() {
    for (String missing : TestPdfGate.properties()) {
      String property = missing.substring(0, missing.indexOf('='));
      MockEnvironment environment = new MockEnvironment();
      TestPdfGate.register((name, value) -> {
        if (!name.equals(property)) {
          environment.setProperty(name, value);
        }
      });
      assertThatIllegalStateException()
          .isThrownBy(() -> read(environment))
          .withMessageStartingWith("Refusing to start: " + property + " is required");
    }
  }

  @Test
  void theLocalModeHasItsOwnValuesAndStillChecksTheRange() {
    PdfGateSettings local = PdfGateSettings.from(new MockEnvironment(), "api", true);
    assertThat(local.maxMemory()).isEqualTo(DataSize.ofMegabytes(160));
    assertThat(local.maxValues()).isEqualTo(5_000_000);
    assertThat(local.cleanup().pendingAbove()).isEqualTo(DataSize.ofMegabytes(64).toBytes());
    assertThat(local.cleanup().longestWait()).isEqualTo(Duration.ofSeconds(5));
    assertThat(local.openDocuments()).isEqualTo(2);

    MockEnvironment environment = new MockEnvironment();
    environment.setProperty(PdfGateSettings.MAX_VALUES, "1");
    assertThatIllegalStateException()
        .isThrownBy(() -> PdfGateSettings.from(environment, "api", true));
  }
}
