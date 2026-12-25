package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.pdf.HostilePdfs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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
            .hasMessageContaining(PdfGateSettings.MAX_VALUES + " is required"));
    outside
        .withPropertyValues(TestPdfGate.properties())
        .run(context -> assertThat(context).hasSingleBean(PdfGate.class));
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "seal", "validator"})
  void theHeapOfTheProcessIsCheckedAndTheMessageNamesTheRole(String role) {
    role(role)
        .withPropertyValues(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .withPropertyValues(TestPdfGate.properties())
        .withPropertyValues(PdfGateSettings.RESERVED_HEAP + "=1TB")
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("the " + role + " role needs 1049088 MB of heap"));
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

  @Test
  void theHeapHoldsTheReserveAndEveryOpenDocument() {
    PdfGateSettings settings =
        new PdfGateSettings("seal", 1_000_000, HostilePdfs.CLEANUP, 3, DataSize.ofMegabytes(400));
    long enough = DataSize.ofMegabytes(400 + 3 * 256).toBytes();

    assertThatCode(() -> settings.requireHeap(enough)).doesNotThrowAnyException();
    assertThatIllegalStateException()
        .isThrownBy(() -> settings.requireHeap(enough - 1))
        .withMessageContainingAll(
            "seal", "1168 MB", "400 MB", "768 MB", PdfGateSettings.OPEN_DOCUMENTS);
  }
}
