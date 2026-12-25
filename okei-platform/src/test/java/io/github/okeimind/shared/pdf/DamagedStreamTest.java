package io.github.okeimind.shared.pdf;

import static io.github.okeimind.shared.pdf.HostilePdfs.ascii;
import static io.github.okeimind.shared.pdf.HostilePdfs.concat;
import static io.github.okeimind.shared.pdf.HostilePdfs.deflate;
import static io.github.okeimind.shared.pdf.TestPdfs.LIMITS;
import static io.github.okeimind.shared.pdf.TestPdfs.pdf;
import static io.github.okeimind.shared.pdf.TestPdfs.refusal;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Compressão danificada no que diz onde estão os objetos. O PDFBox fica com o que leu até o erro, e
 * outros leitores refazem a tabela pelo corpo do arquivo.
 */
@Timeout(60)
class DamagedStreamTest {

  /** Cortado antes da marca de fim, com um bloco inválido depois do conteúdo e sem cabeçalho. */
  private static List<byte[]> damages(byte[] content) {
    byte[] whole = deflate(content, " ", 40);
    byte[] wrongHeader = whole.clone();
    wrongHeader[0] ^= 1;
    int length = content.length;
    byte[] stored = {0x78, 1, 0, (byte) length, 0, (byte) ~length, -1};
    byte[] invalidBlock = {7};
    return List.of(
        Arrays.copyOf(whole, whole.length - 5),
        concat(concat(stored, content), invalidBlock),
        wrongHeader);
  }

  private static byte[] withTable(String entries, byte[] rows) {
    return pdf().body().references(4, "/W[1 4 2]" + entries, rows);
  }

  private static byte[] rows() {
    return pdf().body().rows(4, Map.of());
  }

  /** A tabela lista números a mais, sem uso, para sobrar o que cortar depois das entradas boas. */
  @Test
  void aDamagedReferenceStreamIsRefused() throws IOException {
    String entries = "/Size 5/Filter/FlateDecode";
    byte[] whole = deflate(rows(), " ", 40);

    assertThat(refusal(withTable(entries, whole), LIMITS)).isNull();
    assertThat(refusal(withTable(entries, concat(whole, ascii("\n\0rest"))), LIMITS)).isNull();
    for (byte[] damaged : damages(rows())) {
      assertThat(refusal(withTable(entries, damaged), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  /** Há gerador comum que escreve a soma errada, e os leitores mostram o mesmo conteúdo. */
  @Test
  void aWrongOrMissingChecksumIsNotDamage() throws IOException {
    byte[] whole = deflate(rows(), " ", 40);
    byte[] wrongSum = whole.clone();
    wrongSum[whole.length - 1] ^= 1;

    for (byte[] rows : List.of(wrongSum, Arrays.copyOf(whole, whole.length - 4))) {
      assertThat(refusal(withTable("/Size 5/Filter/FlateDecode", rows), LIMITS)).isNull();
    }
  }

  /** O dano também é visto quando o Flate não é o primeiro filtro. */
  @Test
  void theDamageUnderAnotherFilterIsSeen() throws IOException {
    String entries = "/Size 5/Filter[/ASCIIHexDecode/FlateDecode]";
    byte[] whole = deflate(rows(), " ", 40);

    assertThat(refusal(withTable(entries, hexadecimal(whole)), LIMITS)).isNull();
    for (byte[] damaged : damages(rows())) {
      assertThat(refusal(withTable(entries, hexadecimal(damaged)), LIMITS))
          .isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  private static byte[] hexadecimal(byte[] content) {
    return ascii(HexFormat.of().formatHex(content) + ">");
  }

  /** Sem compressão não há marca de fim: a falta aparece na quantidade de entradas. */
  @Test
  void aReferenceStreamWithFewerRowsThanItDeclaresIsRefused() throws IOException {
    byte[] rows = rows();
    assertThat(refusal(withTable("/Size 5", rows), LIMITS)).isNull();
    assertThat(refusal(withTable("/Size 6", rows), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
    assertThat(refusal(withTable("/Size 6/Index[0 6]", rows), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
  }

  @Test
  void aDamagedObjectStreamIsRefused() throws IOException {
    byte[] content = ascii("5 0 <</A (text)>>");

    assertThat(refusal(withObjectStream(deflate(content, " ", 40)), LIMITS)).isNull();
    for (byte[] damaged : damages(content)) {
      assertThat(refusal(withObjectStream(damaged), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  private static byte[] withObjectStream(byte[] content) {
    HostilePdfs.Writer pdf =
        pdf().body().stream(6, "/Type/ObjStm/N 1/First 4/Filter/FlateDecode", content);
    return pdf.references(7, "/W[1 4 2]/Size 8", pdf.rows(7, Map.of(5, new int[] {6, 0})));
  }

  /**
   * O conteúdo de página e o perfil de cor, que também tem {@code /N}, não dizem onde nada está.
   */
  @Test
  void otherDamagedStreamsAreNotRefused() throws IOException {
    for (String entries : List.of("", "/N 3")) {
      for (byte[] damaged : damages(ascii("q Q"))) {
        byte[] pdf = pdf().body().stream(4, entries + "/Filter/FlateDecode", damaged).table();
        assertThat(refusal(pdf, LIMITS)).as(entries).isNull();
      }
    }
  }
}
