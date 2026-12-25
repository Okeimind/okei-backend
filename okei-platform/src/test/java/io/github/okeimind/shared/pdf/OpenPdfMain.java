package io.github.okeimind.shared.pdf;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.file.Path;
import org.apache.pdfbox.cos.COSObjectKey;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.io.RandomAccessRead;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;

/**
 * Processo filho dos testes de memória: abre um PDF, lê todos os objetos e o conteúdo das páginas,
 * e escreve o fim e o pico de heap em MiB. Sem {@code bounded}, usa o PDFBox puro, para o teste
 * provar que o arquivo derruba quem não se protege.
 */
public final class OpenPdfMain {

  private OpenPdfMain() {}

  public static void main(String[] args) throws Exception {
    PdfLimits limits = new PdfLimits(500, 100_000, 1_000_000, 16 << 20, 64L << 20, 4, 64);
    String end;
    try (RandomAccessRead content = new RandomAccessReadBufferedFile(Path.of(args[1]).toFile())) {
      if (args[0].equals("bounded")) {
        try (BoundedPdf pdf =
            BoundedPdf.open(
                content, limits, IOUtils.createMemoryOnlyStreamCache(), HostilePdfs.CLEANUP)) {
          pdf.checkWholeFile();
          end = "opened " + pdf.pages().size();
          readContents(pdf.document());
        }
      } else {
        var cache = MemoryUsageSetting.setupMixed(8 << 20, limits.totalBytes()).streamCache;
        try (PDDocument document = new PDFParser(content, "", null, null, cache).parse(false)) {
          for (COSObjectKey key : document.getDocument().getXrefTable().keySet()) {
            document.getDocument().getObjectFromPool(key).getObject();
          }
          readContents(document);
          end = "opened " + document.getNumberOfPages();
        }
      }
    } catch (PdfRefusedException e) {
      end = e.refusal().name();
    } catch (OutOfMemoryError e) {
      end = "OutOfMemoryError";
    }
    long peak = 0;
    for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
      if (pool.getType() == MemoryType.HEAP) {
        peak += pool.getPeakUsage().getUsed();
      }
    }
    System.out.println(end + " " + (peak >> 20));
  }

  private static void readContents(PDDocument document) throws Exception {
    for (PDPage page : document.getPages()) {
      if (page.hasContents()) {
        page.getContentsForRandomAccess().close();
      }
    }
  }
}
