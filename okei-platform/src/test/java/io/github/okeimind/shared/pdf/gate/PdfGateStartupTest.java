package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.pdf.HostilePdfs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.util.unit.DataSize;

/** Em que papéis a porta existe e o que recusa a subida deles. */
class PdfGateStartupTest {

  private static ApplicationContextRunner role(String... profiles) {
    return new ApplicationContextRunner()
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profiles))
        .withConfiguration(AutoConfigurations.of(PdfGateAutoConfiguration.class));
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "seal", "validator"})
  void theRolesThatOpenPdfDoNotStartWithoutTheConfiguration(String role) {
    ApplicationContextRunner outside =
        role(role).withPropertyValues(TestEnvironments.OUTSIDE_LOCAL_MODE);
    outside.run(context ->
        assertThat(context)
            .getFailure()
            .rootCause()
            .hasMessageContaining(PdfGateSettings.MAX_MEMORY + " is required"));
    outside
        .withPropertyValues(TestPdfGate.properties())
        .run(context -> assertThat(context).hasSingleBean(PdfGate.class));
  }

  @ParameterizedTest
  @CsvSource({"api, 1049088", "seal, 1049344", "validator, 1049344"})
  void theHeapOfTheProcessIsCheckedAndTheMessageNamesTheRole(String role, String needed) {
    role(role)
        .withPropertyValues(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .withPropertyValues(TestPdfGate.properties())
        .withPropertyValues(PdfGateSettings.RESERVED_HEAP + "=1TB")
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("the " + role + " role needs " + needed + " MB of heap"));
  }

  @Test
  void theWorkerHasNoGate() {
    role("worker")
        .withPropertyValues(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(PdfGate.class));
  }

  @Test
  void theLocalModeStartsWithoutConfiguration() {
    role("api", "test")
        .withPropertyValues(TestEnvironments.TEST)
        .run(context -> assertThat(context).hasSingleBean(PdfGate.class));
  }

  /** Em {@code seal} e {@code validator}, o documento fica aberto junto com uma revisão dele. */
  @ParameterizedTest
  @CsvSource({"api, 256, 1168, 768", "seal, 384, 1552, 1152", "validator, 384, 1552, 1152"})
  void theHeapHoldsTheReserveAndEveryOpenDocument(
      String role, int perDocument, String needed, String documents) {
    PdfGateSettings settings =
        new PdfGateSettings(
            role,
            DataSize.ofMegabytes(160),
            5_000_000,
            HostilePdfs.CLEANUP,
            3,
            DataSize.ofMegabytes(400));
    long enough = DataSize.ofMegabytes(400 + 3 * perDocument).toBytes();

    assertThatCode(() -> settings.requireHeap(enough)).doesNotThrowAnyException();
    assertThatIllegalStateException()
        .isThrownBy(() -> settings.requireHeap(enough - 1))
        .withMessageContainingAll(
            role, needed + " MB", "400 MB", documents + " MB", PdfGateSettings.OPEN_DOCUMENTS);
  }
}
