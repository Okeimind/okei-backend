package io.github.okeimind.shared.pdf.gate;

import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.PdfLimits;
import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.IOException;
import java.util.List;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.jspecify.annotations.Nullable;

/**
 * PDF que passou pela {@link PdfGate}: o documento aberto, os bytes dele e o SHA-256. Só a porta
 * cria. Quem precisa do conteúdo usa {@link #document}; abrir os bytes de novo por outro caminho
 * pode mostrar um documento diferente do que foi conferido.
 *
 * <p>Os limites continuam valendo: qualquer leitura do documento pode sair com {@link
 * PdfRefusedException}.
 */
public final class CheckedPdf implements AutoCloseable {

  private final BoundedPdf document;
  private final OwnedPdfSource source;
  private final String sha256;
  private final PdfLimits limits;
  private @Nullable BoundedPdf revision;

  CheckedPdf(BoundedPdf document, OwnedPdfSource source, String sha256, PdfLimits limits) {
    this.document = document;
    this.source = source;
    this.sha256 = sha256;
    this.limits = limits;
  }

  /** O documento do PDFBox. Quem fecha é esta classe. */
  public PDDocument document() {
    return document.document();
  }

  /** Páginas pelo percurso da árvore ({@link BoundedPdf#pages}). */
  public List<COSDictionary> pages() {
    return document.pages();
  }

  /**
   * Valor antigo dos objetos liberados e ainda referenciados, só para a conferência de conteúdo
   * ativo ({@link BoundedPdf#freedObjects}).
   *
   * @throws IllegalStateException se o arquivo não entrou por {@code admit}
   */
  public List<COSBase> freedObjects() {
    return document.freedObjects();
  }

  /** Os bytes, para copiar ou resumir um trecho, e não para abrir de novo. */
  public PdfSource source() {
    return source;
  }

  /** SHA-256 dos bytes, em hexadecimal minúsculo. */
  public String sha256() {
    return sha256;
  }

  /**
   * Abre a revisão formada pelos primeiros {@code length} bytes, como a que uma assinatura cobre. É
   * outro documento: um objeto que só ela referencia não aparece no final. Por isso é percorrida
   * inteira, com os mesmos limites. Uma por vez.
   *
   * @throws IllegalStateException se a revisão anterior continuar aberta
   * @throws PdfRefusedException se a revisão for recusada
   * @throws IOException se o conteúdo não puder ser lido
   */
  public synchronized BoundedPdf openRevision(long length) throws IOException {
    if (revision != null && revision.isOpen()) {
      throw new IllegalStateException("One PDF revision at a time");
    }
    BoundedPdf opened =
        document.openInside(
            new SourceReader(source, length), limits, IOUtils.createMemoryOnlyStreamCache());
    boolean checked = false;
    try {
      opened.checkWholeFile();
      opened.pages();
      checked = true;
    } finally {
      if (!checked) {
        opened.close();
      }
    }
    revision = opened;
    return opened;
  }

  boolean isOpen() {
    return document.isOpen();
  }

  /** Fecha a revisão aberta e o documento, e apaga os bytes. */
  @Override
  public synchronized void close() throws IOException {
    try (OwnedPdfSource content = source;
        BoundedPdf whole = document;
        BoundedPdf part = revision) {
      // Fecha na ordem inversa, e todos mesmo que um falhe.
    }
  }
}
