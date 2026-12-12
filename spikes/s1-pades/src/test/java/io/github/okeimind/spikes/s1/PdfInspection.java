package io.github.okeimind.spikes.s1;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.cert.CRLException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDPageContentStream.AppendMode;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationText;
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature;
import org.apache.pdfbox.text.PDFTextStripper;
import org.bouncycastle.asn1.ASN1InputStream;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.cms.ContentInfo;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cms.CMSException;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.tsp.TSPException;
import org.bouncycastle.tsp.TimeStampToken;

/** Leitura e alteração de PDFs com o PDFBox, para os testes. */
final class PdfInspection {

  private static final COSName TRANSFORM_METHOD = COSName.getPDFName("TransformMethod");
  private static final COSName TRANSFORM_PARAMS = COSName.getPDFName("TransformParams");
  private static final COSName DSS = COSName.getPDFName("DSS");
  private static final COSName CERTS = COSName.getPDFName("Certs");
  private static final COSName CRLS = COSName.getPDFName("CRLs");
  private static final String DOC_TIMESTAMP_SUBFILTER = "ETSI.RFC3161";
  private static final byte[] EOF_MARKER = "%%EOF".getBytes(StandardCharsets.US_ASCII);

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

  /**
   * Muda o conteúdo da primeira página por gravação incremental: acrescenta um fluxo de conteúdo
   * com uma linha de texto. A página continua a mesma, sem anotação nova.
   */
  static byte[] changePageContentIncrementally(byte[] pdf) {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      PDPage page = document.getPage(0);
      try (PDPageContentStream content =
          new PDPageContentStream(document, page, AppendMode.APPEND, true, true)) {
        content.beginText();
        content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
        content.newLineAtOffset(56, 400);
        content.showText("Texto acrescentado depois do selo (teste)");
        content.endText();
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      document.saveIncremental(out);
      return out.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Texto extraído da página, pelo PDFBox. */
  static String pageText(byte[] pdf, int pageIndex) {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setStartPage(pageIndex + 1);
      stripper.setEndPage(pageIndex + 1);
      return stripper.getText(document);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Acrescenta uma página em branco por gravação incremental. É uma alteração de conteúdo do
   * documento, diferente de uma anotação.
   */
  static byte[] addPageIncrementally(byte[] pdf) {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      document.addPage(new PDPage(PDRectangle.A4));
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      document.saveIncremental(out);
      return out.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Tamanho de cada revisão do PDF: o prefixo que termina em cada marcador {@code %%EOF}, com a
   * quebra de linha que o segue. A última é o arquivo inteiro.
   */
  static List<Integer> revisionLengths(byte[] pdf) {
    List<Integer> lengths = new ArrayList<>();
    for (int at = indexOf(pdf, EOF_MARKER, 0); at >= 0; at = indexOf(pdf, EOF_MARKER, at + 1)) {
      int end = at + EOF_MARKER.length;
      while (end < pdf.length && end < at + EOF_MARKER.length + 2 && isEol(pdf[end])) {
        end++;
      }
      lengths.add(end);
    }
    return lengths;
  }

  /** Indica se o catálogo tem o dicionário /DSS (dados de validação embutidos). */
  static boolean hasDssDictionary(byte[] pdf) {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      return document.getDocumentCatalog().getCOSObject().getCOSDictionary(DSS) != null;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Certificados do array /Certs do dicionário /DSS. */
  static List<X509Certificate> dssCertificates(byte[] pdf) {
    List<X509Certificate> certificates = new ArrayList<>();
    for (byte[] der : dssStreams(pdf, CERTS)) {
      try {
        certificates.add(
            (X509Certificate)
                CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(der)));
      } catch (CertificateException e) {
        throw new IllegalStateException("Invalid certificate in /DSS", e);
      }
    }
    return certificates;
  }

  /** LCRs do array /CRLs do dicionário /DSS. */
  static List<X509CRL> dssCrls(byte[] pdf) {
    List<X509CRL> crls = new ArrayList<>();
    for (byte[] der : dssStreams(pdf, CRLS)) {
      try {
        crls.add(
            (X509CRL)
                CertificateFactory.getInstance("X.509").generateCRL(new ByteArrayInputStream(der)));
      } catch (CertificateException | CRLException e) {
        throw new IllegalStateException("Invalid CRL in /DSS", e);
      }
    }
    return crls;
  }

  /** Número da LCR (extensão {@code cRLNumber}); vazio quando a LCR não tem a extensão. */
  static Optional<BigInteger> crlNumber(X509CRL crl) {
    byte[] extension = crl.getExtensionValue(Extension.cRLNumber.getId());
    if (extension == null) {
      return Optional.empty();
    }
    return Optional.of(
        ASN1Integer.getInstance(ASN1OctetString.getInstance(extension).getOctets())
            .getPositiveValue());
  }

  /** Carimbos de documento ({@code /SubFilter /ETSI.RFC3161}) do PDF, na ordem do arquivo. */
  static List<TimeStampToken> documentTimestamps(byte[] pdf) {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      List<TimeStampToken> tokens = new ArrayList<>();
      for (PDSignature signature : document.getSignatureDictionaries()) {
        if (DOC_TIMESTAMP_SUBFILTER.equals(signature.getSubFilter())) {
          // O /Contents vem completado com zeros: lê só o primeiro objeto DER.
          ContentInfo content;
          try (ASN1InputStream in = new ASN1InputStream(signature.getContents())) {
            content = ContentInfo.getInstance(in.readObject());
          }
          tokens.add(new TimeStampToken(new CMSSignedData(content)));
        }
      }
      return tokens;
    } catch (IOException | CMSException | TSPException e) {
      throw new IllegalStateException("Could not read document timestamps", e);
    }
  }

  private static List<byte[]> dssStreams(byte[] pdf, COSName key) {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      COSDictionary dss = document.getDocumentCatalog().getCOSObject().getCOSDictionary(DSS);
      if (dss == null || dss.getCOSArray(key) == null) {
        return List.of();
      }
      List<byte[]> streams = new ArrayList<>();
      for (COSBase item : dss.getCOSArray(key)) {
        COSBase object = item instanceof COSObject reference ? reference.getObject() : item;
        if (object instanceof COSStream stream) {
          try (InputStream in = stream.createInputStream()) {
            streams.add(in.readAllBytes());
          }
        }
      }
      return streams;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static boolean isEol(byte b) {
    return b == '\n' || b == '\r';
  }

  private static int indexOf(byte[] data, byte[] pattern, int from) {
    outer:
    for (int i = from; i <= data.length - pattern.length; i++) {
      for (int j = 0; j < pattern.length; j++) {
        if (data[i + j] != pattern[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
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
