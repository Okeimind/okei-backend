package io.github.okeimind.shared.pdf.gate;

import io.github.okeimind.shared.pdf.HostilePdfs;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.function.BiConsumer;
import org.springframework.util.unit.DataSize;

/** Porta e conteúdo para os testes, e as propriedades que os papéis dela exigem na subida. */
public final class TestPdfGate {

  /** Valores de produção, com a reserva mínima. */
  private static final Map<String, String> PROPERTIES =
      Map.of(
          PdfGateSettings.MAX_MEMORY, "160MB",
          PdfGateSettings.MAX_VALUES, "5000000",
          PdfGateSettings.NAME_VOLUME, "64MB",
          PdfGateSettings.LONGEST_WAIT, "5s",
          PdfGateSettings.OPEN_DOCUMENTS, "2",
          PdfGateSettings.RESERVED_HEAP, "1MB");

  /** Os da produção. */
  public static final PdfCeilings CEILINGS =
      new PdfCeilings(500, 300_000, 16 << 20, 64L << 20, 4, 64);

  static final long MAX_BYTES = 25L << 20;

  private TestPdfGate() {}

  /** As propriedades no formato {@code nome=valor}, para o teste que sobe um papel da porta. */
  public static String[] properties() {
    return PROPERTIES.entrySet().stream()
        .map(property -> property.getKey() + "=" + property.getValue())
        .toArray(String[]::new);
  }

  public static void register(BiConsumer<String, String> registry) {
    PROPERTIES.forEach(registry);
  }

  public static PdfGate gate(int openDocuments) {
    return gate(openDocuments, new SimpleMeterRegistry());
  }

  static PdfGate gate(int openDocuments, MeterRegistry registry) {
    PdfGateSettings settings =
        new PdfGateSettings(
            "test",
            DataSize.ofMegabytes(160),
            5_000_000,
            HostilePdfs.CLEANUP,
            openDocuments,
            DataSize.ofMegabytes(1));
    return new PdfGate(settings, new PdfGateMetrics(registry, settings.cleanup()));
  }

  public static PdfIntake inFile(byte[] content) {
    try {
      return written(PdfIntake.toTempFile(MAX_BYTES), content);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static PdfIntake inMemory(byte[] content) {
    return written(PdfIntake.inMemory(MAX_BYTES), content);
  }

  private static PdfIntake written(PdfIntake intake, byte[] content) {
    try {
      intake.output().write(content);
      return intake;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
