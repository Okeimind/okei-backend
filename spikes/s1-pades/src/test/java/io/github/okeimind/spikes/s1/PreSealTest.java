package io.github.okeimind.spikes.s1;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Arrays;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.util.Version;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Pré-selo gravado uma vez, manifesto com o hash dele e o comportamento da regeração. */
class PreSealTest {

  private static final Instant CREATED_AT = Instant.parse("2026-01-05T12:00:00Z");
  private static final byte[] TRAILER_ID = "/ID [".getBytes(StandardCharsets.US_ASCII);

  @TempDir Path temp;

  @Test
  void runsPdfbox308OnJdk25() {
    assertThat(Runtime.version().feature()).isEqualTo(25);
    assertThat(Version.getVersion()).isEqualTo("3.0.8");
    assertThat(PdfInspection.pageCount(S1Pades.preSeal(S1Pades.testDocument(CREATED_AT))))
        .isEqualTo(1);
  }

  @Test
  void storesThePreSealOnceAndRecordsItsSha256() throws Exception {
    byte[] preSeal = S1Pades.preSeal(S1Pades.testDocument(CREATED_AT));
    Path stored = temp.resolve("pre-selo.pdf");

    Files.write(stored, preSeal, StandardOpenOption.CREATE_NEW);
    String recorded = S1Pades.sha256Hex(Files.readAllBytes(stored));
    Files.writeString(SpikeOutput.dir().resolve("pre-selo.sha256"), recorded + "\n");

    assertThat(recorded).hasSize(64).isEqualTo(S1Pades.sha256Hex(preSeal));
  }

  @Test
  void manifestDeclaresTheSha256OfTheStoredPreSealAndKeepsItAsPrefix() throws Exception {
    Path stored = temp.resolve("pre-selo.pdf");
    Files.write(
        stored, S1Pades.preSeal(S1Pades.testDocument(CREATED_AT)), StandardOpenOption.CREATE_NEW);
    byte[] storedBytes = Files.readAllBytes(stored);

    byte[] withManifest = S1Pades.appendManifest(storedBytes);

    assertThat(S1Pades.declaredPreSealHash(withManifest))
        .contains(S1Pades.sha256Hex(Files.readAllBytes(stored)));
    assertThat(PdfInspection.pageCount(withManifest)).isEqualTo(2);
    assertThat(
            Arrays.equals(storedBytes, 0, storedBytes.length, withManifest, 0, storedBytes.length))
        .as("o pré-selo gravado é prefixo do PDF com manifesto")
        .isTrue();
  }

  @Test
  void regeneratingThePreSealFromTheSameBytesRepeatsTheOutput() {
    byte[] original = S1Pades.testDocument(CREATED_AT);

    assertThat(S1Pades.preSeal(original)).isEqualTo(S1Pades.preSeal(original));
  }

  @Test
  void newDocumentsDifferOnlyInTheTrailerIdThatPdfboxDerivesFromTheTime() throws Exception {
    byte[] first = S1Pades.testDocument(CREATED_AT);
    waitForTheNextMillisecond();
    byte[] second = S1Pades.testDocument(CREATED_AT);

    assertThat(first).isNotEqualTo(second);
    assertThat(withoutTrailerId(first)).isEqualTo(withoutTrailerId(second));
  }

  @Test
  void regeneratingThePreSealOfAnInputWithoutTrailerIdChangesBytesAndDeclaredHash()
      throws Exception {
    byte[] original = withoutTrailerId(S1Pades.testDocument(CREATED_AT));
    try (PDDocument document = Loader.loadPDF(original)) {
      assertThat(document.getDocument().getDocumentID()).isNull();
    }
    Path stored = temp.resolve("pre-selo.pdf");
    Files.write(stored, S1Pades.preSeal(original), StandardOpenOption.CREATE_NEW);
    waitForTheNextMillisecond();

    byte[] regenerated = S1Pades.preSeal(original);

    assertThat(regenerated).isNotEqualTo(Files.readAllBytes(stored));
    assertThat(S1Pades.declaredPreSealHash(S1Pades.appendManifest(regenerated)))
        .as("um manifesto montado sobre a regeração não confere com o arquivo gravado")
        .isPresent()
        .get()
        .isNotEqualTo(S1Pades.sha256Hex(Files.readAllBytes(stored)));
  }

  /**
   * Troca o /ID do dicionário do trailer (aqui, do fluxo de xref) por espaços do mesmo tamanho. Os
   * deslocamentos do arquivo continuam válidos.
   */
  static byte[] withoutTrailerId(byte[] pdf) {
    byte[] copy = pdf.clone();
    int start = indexOf(copy, TRAILER_ID);
    assertThat(start).as("/ID no trailer").isNotNegative();
    int end = start;
    while (copy[end] != ']') {
      end++;
    }
    Arrays.fill(copy, start, end + 1, (byte) ' ');
    return copy;
  }

  private static int indexOf(byte[] data, byte[] pattern) {
    outer:
    for (int i = 0; i <= data.length - pattern.length; i++) {
      for (int j = 0; j < pattern.length; j++) {
        if (data[i + j] != pattern[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  /** O /ID gerado pelo PDFBox usa os milissegundos do relógio do sistema. */
  private static void waitForTheNextMillisecond() throws InterruptedException {
    long start = System.currentTimeMillis();
    while (System.currentTimeMillis() == start) {
      Thread.sleep(1);
    }
  }
}
