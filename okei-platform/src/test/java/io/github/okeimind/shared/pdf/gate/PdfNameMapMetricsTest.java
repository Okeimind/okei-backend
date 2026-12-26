package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.HostilePdfs;
import io.github.okeimind.shared.pdf.NameMemory;
import io.github.okeimind.shared.pdf.PdfBusyException;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** As métricas da porta, sem nenhum dado do arquivo. */
class PdfNameMapMetricsTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  @Test
  void theMetersFollowTheNameMemory() {
    AtomicReference<NameMemory> memory =
        new AtomicReference<>(new NameMemory(0, 0, 0, 0, Duration.ZERO));
    PdfGateMetrics metrics = new PdfGateMetrics(registry, HostilePdfs.CLEANUP, memory::get);
    assertThat(registry.get(PdfGateMetrics.CLEANUP_PENDING).gauge().value()).isZero();

    memory.set(new NameMemory(2, (64L << 20) + 1, 7, 3, Duration.ofMillis(1500)));

    assertThat(registry.get(PdfGateMetrics.OPEN_DOCUMENTS).gauge().value()).isEqualTo(2);
    assertThat(registry.get(PdfGateMetrics.RETAINED_NAMES).gauge().value())
        .isEqualTo((64L << 20) + 1);
    assertThat(registry.get(PdfGateMetrics.CLEANUP_PENDING).gauge().value()).isEqualTo(1);
    assertThat(registry.get(PdfGateMetrics.CLEANUPS).functionCounter().count()).isEqualTo(7);
    assertThat(registry.get(PdfGateMetrics.WAIT).functionTimer().count()).isEqualTo(3);
    assertThat(registry.get(PdfGateMetrics.WAIT).functionTimer().totalTime(TimeUnit.SECONDS))
        .isEqualTo(1.5);

    metrics.refused(new PdfBusyException(PdfBusyException.Reason.CLEANUP));
    assertThat(refusals("cleanup")).isEqualTo(1);
    assertThat(refusals("permits")).isZero();
  }

  @Test
  void theGateCountsItsDocumentsCleanupsAndRefusals() throws IOException {
    PdfGate gate = TestPdfGate.gate(1, registry);
    double before = registry.get(PdfGateMetrics.CLEANUPS).functionCounter().count();
    try (PdfUse use = gate.enter();
        CheckedPdf pdf =
            use.admit(TestPdfGate.inFile(HostilePdfs.ownNames("m", 5)), TestPdfGate.CEILINGS)) {
      assertThat(pdf.pages()).hasSize(1);
      assertThat(registry.get(PdfGateMetrics.OPEN_DOCUMENTS).gauge().value()).isEqualTo(1);
      assertThat(registry.get(PdfGateMetrics.RETAINED_NAMES).gauge().value()).isPositive();
      assertThatThrownBy(gate::enter).isInstanceOf(PdfBusyException.class);
    }
    assertThat(registry.get(PdfGateMetrics.OPEN_DOCUMENTS).gauge().value()).isZero();
    assertThat(registry.get(PdfGateMetrics.CLEANUPS).functionCounter().count())
        .isGreaterThan(before);
    assertThat(BoundedPdf.nameMemory().retainedBytes()).isZero();
    assertThat(refusals("permits")).isEqualTo(1);
  }

  @Test
  void theOnlyTagIsTheReasonOfTheRefusal() {
    TestPdfGate.gate(1, registry);
    assertThat(registry.getMeters())
        .extracting(Meter::getId)
        .isNotEmpty()
        .allSatisfy(id -> {
          if (id.getName().equals(PdfGateMetrics.REFUSALS)) {
            assertThat(id.getTags()).hasSize(1);
            assertThat(id.getTag("reason")).isIn("permits", "cleanup");
          } else {
            assertThat(id.getTags()).isEmpty();
          }
        });
  }

  private double refusals(String reason) {
    return registry.get(PdfGateMetrics.REFUSALS).tag("reason", reason).counter().count();
  }
}
