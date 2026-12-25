package io.github.okeimind.shared.pdf.gate;

import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.NameCleanup;
import io.github.okeimind.shared.pdf.NameMemory;
import io.github.okeimind.shared.pdf.PdfBusyException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Métricas da porta. Nenhuma leva dado do arquivo nem da conta. {@code okei.pdf.gate.refusals} tem
 * o rótulo {@code reason} ({@link PdfBusyException.Reason}).
 */
final class PdfGateMetrics {

  static final String OPEN_DOCUMENTS = "okei.pdf.documents.open";
  static final String RETAINED_NAMES = "okei.pdf.names.retained";
  static final String CLEANUP_PENDING = "okei.pdf.names.cleanup.pending";
  static final String CLEANUPS = "okei.pdf.names.cleanups";
  static final String WAIT = "okei.pdf.gate.wait";
  static final String REFUSALS = "okei.pdf.gate.refusals";

  private final Map<PdfBusyException.Reason, Counter> refusals =
      new EnumMap<>(PdfBusyException.Reason.class);

  PdfGateMetrics(MeterRegistry registry, NameCleanup cleanup) {
    this(registry, cleanup, BoundedPdf::nameMemory);
  }

  PdfGateMetrics(MeterRegistry registry, NameCleanup cleanup, Supplier<NameMemory> memory) {
    Gauge.builder(OPEN_DOCUMENTS, () -> memory.get().openDocuments())
        .description("PDFs abertos no processo")
        .register(registry);
    Gauge.builder(RETAINED_NAMES, () -> memory.get().retainedBytes())
        .description("Teto do que os nomes lidos ocupam até a próxima limpeza")
        .baseUnit("bytes")
        .register(registry);
    Gauge.builder(
            CLEANUP_PENDING, () -> memory.get().retainedBytes() > cleanup.pendingAbove() ? 1 : 0)
        .description("1 quando a limpeza espera os PDFs abertos fecharem")
        .register(registry);
    FunctionCounter.builder(CLEANUPS, memory, source -> source.get().cleanups())
        .description("Limpezas da memória dos nomes")
        .register(registry);
    FunctionTimer.builder(
            WAIT,
            memory,
            source -> source.get().waits(),
            source -> source.get().waited().toNanos(),
            TimeUnit.NANOSECONDS)
        .description("Espera das aberturas pela limpeza")
        .register(registry);
    for (PdfBusyException.Reason reason : PdfBusyException.Reason.values()) {
      refusals.put(
          reason,
          Counter.builder(REFUSALS)
              .description("Aberturas recusadas porque o processo está ocupado")
              .tag("reason", reason.name().toLowerCase(Locale.ROOT))
              .register(registry));
    }
  }

  PdfBusyException refused(PdfBusyException refusal) {
    refusals.get(refusal.reason()).increment();
    return refusal;
  }
}
