package io.github.okeimind.shared.pdf.gate;

import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.PdfBusyException;
import io.github.okeimind.shared.pdf.PdfLimits;
import java.io.IOException;
import java.util.concurrent.Semaphore;
import org.apache.pdfbox.io.IOUtils;

/**
 * Porta única do PDF de terceiro. Cada uso é um {@link PdfUse}, aberto com {@code try} com
 * recursos, e ocupa uma das vagas do processo até fechar. Sem vaga, a entrada é recusada na hora,
 * sem fila: a memória reservada é a dos usos em curso, e quem chama pede para tentar de novo.
 *
 * <pre>{@code
 * try (PdfUse use = gate.enter();
 *     CheckedPdf pdf = use.admit(intake, ceilings)) {
 *   // pdf.document() é o único documento a usar
 * }
 * }</pre>
 */
public final class PdfGate {

  private final PdfGateSettings settings;
  private final PdfGateMetrics metrics;
  private final Semaphore permits;

  PdfGate(PdfGateSettings settings, PdfGateMetrics metrics) {
    this.settings = settings;
    this.metrics = metrics;
    this.permits = new Semaphore(settings.openDocuments());
  }

  /**
   * Ocupa uma vaga. Ela só volta no fechamento, mesmo que quem chamou tenha desistido de esperar.
   *
   * @throws PdfBusyException se todas estiverem em uso
   */
  public PdfUse enter() {
    if (!permits.tryAcquire()) {
      throw metrics.refused(new PdfBusyException(PdfBusyException.Reason.PERMITS));
    }
    return new PdfUse(this);
  }

  void leave() {
    permits.release();
  }

  PdfLimits limits(PdfCeilings ceilings) {
    return ceilings.within(settings.maxValues(), settings.maxMemory().toBytes());
  }

  BoundedPdf open(PdfSource source, PdfLimits limits) throws IOException {
    try {
      return BoundedPdf.open(
          new SourceReader(source, source.size()),
          limits,
          IOUtils.createMemoryOnlyStreamCache(),
          settings.cleanup());
    } catch (PdfBusyException e) {
      throw metrics.refused(e);
    }
  }
}
