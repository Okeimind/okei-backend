package io.github.okeimind.spikes.s1;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationText;

/** Leitura e alteração de PDFs com o PDFBox, para os testes. */
final class PdfInspection {

  private static final COSName TRANSFORM_METHOD = COSName.getPDFName("TransformMethod");
  private static final COSName TRANSFORM_PARAMS = COSName.getPDFName("TransformParams");

  private PdfInspection() {}

  /**
   * Valor de /P da assinatura de certificação: o dicionário de assinatura apontado por /Perms
   * /DocMDP no catálogo, com uma referência /TransformMethod /DocMDP. Vazio quando o PDF não tem
   * assinatura de certificação.
   */
  static OptionalInt docMdpPermission(byte[] pdf) {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      COSDictionary perms =
          document.getDocumentCatalog().getCOSObject().getCOSDictionary(COSName.PERMS);
      if (perms == null) {
        return OptionalInt.empty();
      }
      COSDictionary signature = perms.getCOSDictionary(COSName.DOCMDP);
      if (signature == null) {
        return OptionalInt.empty();
      }
      COSArray references = signature.getCOSArray(COSName.REFERENCE);
      if (references == null) {
        return OptionalInt.empty();
      }
      for (COSBase item : references) {
        if (item instanceof COSDictionary reference
            && COSName.DOCMDP.equals(reference.getCOSName(TRANSFORM_METHOD))) {
          COSDictionary params = reference.getCOSDictionary(TRANSFORM_PARAMS);
          return params == null ? OptionalInt.empty() : OptionalInt.of(params.getInt(COSName.P, 2));
        }
      }
      return OptionalInt.empty();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Acrescenta uma anotação de texto na primeira página por gravação incremental, com {@link
   * PDDocument#saveIncremental(java.io.OutputStream)}. O PDFBox 3.0 registra sozinho a alteração do
   * /Annots da página; a página alterada e a anotação nova entram na revisão nova.
   */
  static byte[] addTextAnnotationIncrementally(byte[] pdf) {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      PDPage page = document.getPage(0);
      PDAnnotationText note = new PDAnnotationText();
      note.setRectangle(new PDRectangle(480, 760, 20, 20));
      note.setContents("Nota acrescentada depois do selo (teste)");
      List<PDAnnotation> annotations = new ArrayList<>(page.getAnnotations());
      annotations.add(note);
      page.setAnnotations(annotations);
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      document.saveIncremental(out);
      return out.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static int annotationCount(byte[] pdf, int pageIndex) {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      return document.getPage(pageIndex).getAnnotations().size();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static int pageCount(byte[] pdf) {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      return document.getNumberOfPages();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
