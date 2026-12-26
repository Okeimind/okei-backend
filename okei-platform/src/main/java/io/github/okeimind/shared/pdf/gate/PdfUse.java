package io.github.okeimind.shared.pdf.gate;

import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.PdfBusyException;
import io.github.okeimind.shared.pdf.PdfLimits;
import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Um uso da {@link PdfGate}, de uma requisição ou de um job. Abre um documento por vez, porque a
 * memória reservada é a de um; o seguinte só abre depois que o anterior fechou.
 *
 * <p>Todo método recebe um {@link PdfIntake} e passa a ser dono dele, também quando recusa.
 */
public final class PdfUse implements AutoCloseable {

  private final PdfGate gate;
  private @Nullable CheckedPdf current;
  private boolean openedThirdParty;
  private boolean closed;

  PdfUse(PdfGate gate) {
    this.gate = gate;
  }

  /**
   * Conferência de entrada: abre o PDF e o percorre inteiro. É o caminho de todo arquivo que chega
   * de fora.
   *
   * @throws PdfRefusedException se o arquivo for recusado
   * @throws PdfBusyException se a limpeza da memória dos nomes esperou demais
   * @throws IOException se o conteúdo não puder ser lido
   */
  public synchronized CheckedPdf admit(PdfIntake intake, PdfCeilings ceilings) throws IOException {
    CheckedPdf pdf = open(intake, ceilings, null, true);
    openedThirdParty = true;
    return pdf;
  }

  /**
   * Abre de novo um PDF que já passou por {@link #admit}, do mesmo modo e com os mesmos limites,
   * sem percorrê-lo inteiro.
   *
   * @param sha256 o {@link CheckedPdf#sha256()} registrado na entrada
   * @throws PdfDigestMismatchException se o conteúdo for outro ou o resumo for nulo; nada é aberto
   * @throws PdfRefusedException se o arquivo for recusado
   * @throws PdfBusyException se a limpeza da memória dos nomes esperou demais
   * @throws IOException se o conteúdo não puder ser lido
   */
  public synchronized CheckedPdf reopen(PdfIntake intake, String sha256, PdfCeilings ceilings)
      throws IOException {
    // Quem chama lê o valor do banco; nulo, open() abriria sem conferir e sem percorrer o arquivo.
    if (sha256 == null) {
      intake.close();
      throw new PdfDigestMismatchException();
    }
    CheckedPdf pdf = open(intake, ceilings, sha256, false);
    openedThirdParty = true;
    return pdf;
  }

  /**
   * Abre o PDF que a plataforma produziu a partir de um documento deste mesmo uso, já fechado.
   *
   * @throws IllegalStateException se este uso ainda não abriu o documento de origem
   * @throws PdfRefusedException se o arquivo for recusado
   * @throws PdfBusyException se a limpeza da memória dos nomes esperou demais
   * @throws IOException se o conteúdo não puder ser lido
   */
  public synchronized CheckedPdf openProduced(PdfIntake intake, PdfCeilings ceilings)
      throws IOException {
    if (!openedThirdParty) {
      intake.close();
      throw new IllegalStateException("This use has not opened the PDF this one was made from");
    }
    return open(intake, ceilings, null, false);
  }

  private CheckedPdf open(
      PdfIntake intake, PdfCeilings ceilings, @Nullable String expected, boolean whole)
      throws IOException {
    OwnedPdfSource source = intake.finish();
    BoundedPdf document = null;
    try {
      if (closed || (current != null && current.isOpen())) {
        throw new IllegalStateException("A PDF use opens one document at a time, before it closes");
      }
      String sha256 = Digests.sha256(source);
      if (expected != null && !sameDigest(expected, sha256)) {
        throw new PdfDigestMismatchException();
      }
      PdfLimits limits = gate.limits(ceilings);
      document = gate.open(source, limits);
      if (whole) {
        document.checkWholeFile();
        document.pages();
      }
      CheckedPdf pdf = new CheckedPdf(document, source, sha256, limits);
      current = pdf;
      return pdf;
    } catch (IOException | RuntimeException | Error e) {
      closeAfter(e, document);
      closeAfter(e, source);
      throw e;
    }
  }

  private static boolean sameDigest(String expected, String actual) {
    return MessageDigest.isEqual(
        expected.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
        actual.getBytes(StandardCharsets.UTF_8));
  }

  private static void closeAfter(Throwable failure, @Nullable AutoCloseable resource) {
    if (resource == null) {
      return;
    }
    try {
      resource.close();
    } catch (Exception e) {
      failure.addSuppressed(e);
    }
  }

  /** Fecha o documento que ainda estiver aberto e devolve a vaga. */
  @Override
  public synchronized void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    try {
      if (current != null) {
        current.close();
      }
    } finally {
      gate.leave();
    }
  }
}
