package io.github.okeimind.spikes.s1;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.OptionalInt;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;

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

  static int pageCount(byte[] pdf) {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      return document.getNumberOfPages();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
