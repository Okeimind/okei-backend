package io.github.okeimind.spikes.s1;

import eu.europa.esig.dss.enumerations.CertificationPermission;
import eu.europa.esig.dss.enumerations.DigestAlgorithm;
import eu.europa.esig.dss.enumerations.SignatureAlgorithm;
import eu.europa.esig.dss.enumerations.SignatureLevel;
import eu.europa.esig.dss.model.DSSDocument;
import eu.europa.esig.dss.model.InMemoryDocument;
import eu.europa.esig.dss.model.SignatureValue;
import eu.europa.esig.dss.model.ToBeSigned;
import eu.europa.esig.dss.model.x509.CertificateToken;
import eu.europa.esig.dss.pades.PAdESSignatureParameters;
import eu.europa.esig.dss.pades.signature.PAdESService;
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDefaultObjectFactory;
import eu.europa.esig.dss.spi.DSSUtils;
import eu.europa.esig.dss.spi.validation.CertificateVerifier;
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier;
import eu.europa.esig.dss.spi.x509.tsp.TSPSource;
import io.github.okeimind.spikes.s1.signer.SignatureAlgorithmId;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDPageContentStream.AppendMode;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.text.PDFTextStripper;

/**
 * Fluxo do spike S1, parte 1.
 *
 * <ol>
 *   <li>{@link #testDocument}: PDF de teste com texto e imagem fictícios.
 *   <li>{@link #preSeal}: o pré-selo, com a imagem de assinatura desenhada na página, regravado por
 *       inteiro pelo PDFBox. O chamador grava esses bytes uma vez.
 *   <li>{@link #appendManifest}: a página de manifesto, que declara o SHA-256 do pré-selo, entra
 *       por gravação incremental do PDFBox. O pré-selo fica como prefixo exato do resultado.
 *   <li>{@link #seal}: selo PAdES B-B com /DocMDP P=1 pelo DSS, por assinatura externa. O DSS
 *       entrega os dados a assinar, o fluxo calcula o SHA-256 e o assinante recebe só esse digest.
 * </ol>
 */
public final class S1Pades {

  /** Rótulo da linha do manifesto que declara o hash do pré-selo. */
  public static final String PRE_SEAL_HASH_LABEL = "SHA-256 do pré-selo:";

  private static final Pattern DECLARED_HASH =
      Pattern.compile("SHA-256 do pr\\S*-selo:\\s*([0-9a-f]{64})");
  private static final byte[] EOF_MARKER = "%%EOF".getBytes(StandardCharsets.US_ASCII);
  private static final float MARGIN = 56;

  private S1Pades() {}

  /** Assinatura de um digest pelo componente externo. */
  @FunctionalInterface
  public interface DigestSigning {
    byte[] sign(byte[] digest, SignatureAlgorithmId algorithm);
  }

  /** PDF de teste de uma página, com texto e uma imagem fictícia gerados por código. */
  public static byte[] testDocument(Instant createdAt) {
    try (PDDocument document = new PDDocument()) {
      PDPage page = new PDPage(PDRectangle.A4);
      document.addPage(page);
      PDDocumentInformation info = document.getDocumentInformation();
      info.setTitle("Documento de teste");
      info.setCreationDate(calendar(createdAt));
      PDImageXObject logo = LosslessFactory.createFromImage(document, blocksImage());
      try (PDPageContentStream content = new PDPageContentStream(document, page)) {
        float top = page.getMediaBox().getHeight() - MARGIN;
        writeLines(
            content,
            top,
            14,
            List.of(
                "Documento de teste",
                "Conteúdo fictício gerado pelo spike de selo.",
                "Nenhum dado deste arquivo se refere a pessoa ou empresa real."));
        content.drawImage(logo, MARGIN, top - 160, 120, 60);
      }
      return save(document);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Pré-selo: desenha a imagem de assinatura e a legenda na primeira página e regrava o documento
   * inteiro. Se a entrada não tem /ID no trailer, o PDFBox gera um a partir da hora, e duas
   * chamadas com a mesma entrada dão bytes diferentes. Por isso o chamador grava o resultado uma
   * vez e deriva o resto dos bytes gravados.
   */
  public static byte[] preSeal(byte[] original) {
    try (PDDocument document = Loader.loadPDF(original)) {
      PDPage page = document.getPage(0);
      PDImageXObject signature = LosslessFactory.createFromImage(document, signatureImage());
      try (PDPageContentStream content =
          new PDPageContentStream(document, page, AppendMode.APPEND, true, true)) {
        content.drawImage(signature, MARGIN, 120, 160, 50);
        writeLines(content, 108, 9, List.of("Assinado eletronicamente por Signatário 1 (teste)"));
      }
      return save(document);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Acrescenta a página de manifesto por gravação incremental ({@link
   * PDDocument#saveIncremental(java.io.OutputStream)}). O manifesto declara o SHA-256 dos bytes
   * recebidos, e esses bytes são o prefixo exato do resultado: o {@code saveIncremental} copia a
   * entrada sem mudança e acrescenta a revisão nova depois dela.
   */
  public static byte[] appendManifest(byte[] storedPreSeal) {
    String preSealHash = sha256Hex(storedPreSeal);
    try (PDDocument document = Loader.loadPDF(storedPreSeal)) {
      PDPage page = new PDPage(PDRectangle.A4);
      document.addPage(page);
      try (PDPageContentStream content = new PDPageContentStream(document, page)) {
        writeLines(
            content,
            page.getMediaBox().getHeight() - MARGIN,
            10,
            List.of(
                "Manifesto de assinaturas (teste)",
                "Documento: documento-de-teste.pdf",
                "Signatário 1 (teste): assinatura eletrônica com código de uso único",
                PRE_SEAL_HASH_LABEL + " " + preSealHash,
                "Conteúdo fictício gerado pelo spike de selo."));
      }
      // O PDFBox 3.0 registra sozinho a alteração da árvore de páginas feita por addPage; a
      // revisão nova leva a página, o conteúdo e o dicionário /Pages, sem setNeedToBeUpdated.
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      document.saveIncremental(out);
      return out.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Parâmetros do selo: PAdES B-B, SHA-256, certificação sem alterações permitidas (P=1). */
  public static PAdESSignatureParameters sealParameters(
      List<X509Certificate> chain, Instant signingTime) {
    PAdESSignatureParameters parameters = new PAdESSignatureParameters();
    parameters.setSignatureLevel(SignatureLevel.PAdES_BASELINE_B);
    parameters.setDigestAlgorithm(DigestAlgorithm.SHA256);
    parameters.setSigningCertificate(new CertificateToken(chain.getFirst()));
    parameters.setCertificateChain(chain.stream().map(CertificateToken::new).toList());
    parameters.setPermission(CertificationPermission.NO_CHANGE_PERMITTED);
    parameters.setReason("Selo de teste");
    parameters.bLevel().setSigningDate(Date.from(signingTime));
    return parameters;
  }

  /**
   * Sela o PDF por assinatura externa: {@code getDataToSign}, SHA-256 dos dados a assinar,
   * assinatura do digest pelo componente externo e {@code signDocument} com o valor devolvido.
   */
  public static SealResult seal(
      byte[] pdf, List<X509Certificate> chain, Instant signingTime, DigestSigning signer) {
    PAdESService service = new PAdESService(new CommonCertificateVerifier());
    service.setPdfObjFactory(new PdfBoxDefaultObjectFactory());
    PAdESSignatureParameters parameters = sealParameters(chain, signingTime);
    DSSDocument document = new InMemoryDocument(pdf);

    ToBeSigned dataToSign = service.getDataToSign(document, parameters);
    byte[] digest = DSSUtils.digest(DigestAlgorithm.SHA256, dataToSign.getBytes());
    byte[] signatureValue = signer.sign(digest.clone(), SignatureAlgorithmId.RSA_PKCS1_SHA256);
    DSSDocument signed =
        service.signDocument(
            document,
            parameters,
            new SignatureValue(SignatureAlgorithm.RSA_SHA256, signatureValue));
    return new SealResult(digest, DSSUtils.toByteArray(signed));
  }

  /**
   * Estende o PDF selado para {@code level} por gravação incremental, com o carimbo pedido ao
   * {@code tsp} e a revogação buscada pelas fontes do {@code verifier}.
   *
   * <p>Para {@link SignatureLevel#PAdES_BASELINE_LT}, o DSS acrescenta um carimbo de documento
   * sobre a assinatura (o carimbo de assinatura do PAdES estendido) e depois o dicionário DSS, com
   * os certificados e as LCRs. Para {@link SignatureLevel#PAdES_BASELINE_LTA}, acrescenta os dados
   * de validação que faltam e um novo carimbo de documento. O instante {@code now} é a data das
   * conferências que o DSS faz antes de estender (certificado de selo vencido ou revogado).
   */
  public static byte[] extend(
      byte[] pdf, SignatureLevel level, Instant now, TSPSource tsp, CertificateVerifier verifier) {
    if (level != SignatureLevel.PAdES_BASELINE_T
        && level != SignatureLevel.PAdES_BASELINE_LT
        && level != SignatureLevel.PAdES_BASELINE_LTA) {
      throw new IllegalArgumentException("Unsupported extension level: " + level);
    }
    PAdESService service = new PAdESService(verifier);
    service.setPdfObjFactory(new PdfBoxDefaultObjectFactory());
    service.setTspSource(tsp);
    PAdESSignatureParameters parameters = new PAdESSignatureParameters();
    parameters.setSignatureLevel(level);
    parameters.setDigestAlgorithm(DigestAlgorithm.SHA256);
    parameters.bLevel().setSigningDate(Date.from(now));
    parameters.getSignatureTimestampParameters().setDigestAlgorithm(DigestAlgorithm.SHA256);
    parameters.getArchiveTimestampParameters().setDigestAlgorithm(DigestAlgorithm.SHA256);
    return DSSUtils.toByteArray(service.extendDocument(new InMemoryDocument(pdf), parameters));
  }

  /**
   * Resultado do selo.
   *
   * @param dataToSignDigest SHA-256 dos dados a assinar, o que foi enviado ao assinante
   * @param sealed PDF selado
   */
  public record SealResult(byte[] dataToSignDigest, byte[] sealed) {}

  /** Lê o hash do pré-selo declarado na última página do PDF. */
  public static Optional<String> declaredPreSealHash(byte[] pdf) {
    try (PDDocument document = Loader.loadPDF(pdf)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setStartPage(document.getNumberOfPages());
      stripper.setEndPage(document.getNumberOfPages());
      Matcher matcher = DECLARED_HASH.matcher(stripper.getText(document));
      return matcher.find() ? Optional.of(matcher.group(1)) : Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Recupera o pré-selo do PDF final: procura, entre os prefixos que terminam num marcador {@code
   * %%EOF} (com ou sem a quebra de linha que o segue), o que tem o SHA-256 declarado.
   */
  public static Optional<byte[]> recoverPreSeal(byte[] finalPdf, String declaredSha256Hex) {
    for (int at = indexOf(finalPdf, EOF_MARKER, 0);
        at >= 0;
        at = indexOf(finalPdf, EOF_MARKER, at + 1)) {
      int end = at + EOF_MARKER.length;
      for (int extra = 0; extra <= 2 && end + extra <= finalPdf.length; extra++) {
        if (extra > 0 && !isEol(finalPdf[end + extra - 1])) {
          break;
        }
        byte[] candidate = Arrays.copyOf(finalPdf, end + extra);
        if (sha256Hex(candidate).equals(declaredSha256Hex)) {
          return Optional.of(candidate);
        }
      }
    }
    return Optional.empty();
  }

  public static String sha256Hex(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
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

  private static void writeLines(
      PDPageContentStream content, float top, float size, List<String> lines) throws IOException {
    PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
    content.beginText();
    content.setFont(font, size);
    content.setLeading(size * 1.5f);
    content.newLineAtOffset(MARGIN, top);
    for (String line : lines) {
      content.showText(line);
      content.newLine();
    }
    content.endText();
  }

  private static byte[] save(PDDocument document) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    document.save(out);
    return out.toByteArray();
  }

  private static GregorianCalendar calendar(Instant instant) {
    GregorianCalendar calendar = new GregorianCalendar(TimeZone.getTimeZone(ZoneOffset.UTC));
    calendar.setTimeInMillis(instant.toEpochMilli());
    return calendar;
  }

  /** Imagem fictícia do documento: blocos coloridos. */
  private static BufferedImage blocksImage() {
    BufferedImage image = new BufferedImage(120, 60, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = image.createGraphics();
    try {
      g.setColor(Color.WHITE);
      g.fillRect(0, 0, 120, 60);
      g.setColor(new Color(0x2f, 0x6f, 0xb3));
      g.fillRect(4, 4, 52, 52);
      g.setColor(new Color(0xe0, 0x8a, 0x1e));
      g.fillRect(64, 4, 52, 52);
    } finally {
      g.dispose();
    }
    return image;
  }

  /** Imagem fictícia de assinatura: um traço ondulado. */
  private static BufferedImage signatureImage() {
    BufferedImage image = new BufferedImage(320, 100, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = image.createGraphics();
    try {
      g.setColor(Color.WHITE);
      g.fillRect(0, 0, 320, 100);
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
      g.setColor(new Color(0x1a, 0x2a, 0x6c));
      g.setStroke(new BasicStroke(3));
      int previousX = 10;
      int previousY = 50;
      for (int x = 14; x < 310; x += 4) {
        int y = 50 + (int) Math.round(28 * Math.sin(x / 18.0) * Math.cos(x / 53.0));
        g.drawLine(previousX, previousY, x, y);
        previousX = x;
        previousY = y;
      }
    } finally {
      g.dispose();
    }
    return image;
  }
}
