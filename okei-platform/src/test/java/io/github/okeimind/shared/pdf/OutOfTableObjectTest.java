package io.github.okeimind.shared.pdf;

import static io.github.okeimind.shared.pdf.TestPdfs.LIMITS;
import static io.github.okeimind.shared.pdf.TestPdfs.pdf;
import static io.github.okeimind.shared.pdf.TestPdfs.refusal;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Referência a objeto que a tabela não lista: escondido no corpo do arquivo ou inexistente. */
@Timeout(60)
class OutOfTableObjectTest {

  /** O objeto 9 está no corpo e a tabela não o lista; um leitor tolerante o acharia. */
  @Test
  void aReferenceToAnObjectMissingFromTheTableIsRefused() throws IOException {
    for (String header : List.of("9 0 obj", "9 0 obj<<", "9\n0\nobj", "7 9 0 obj", "1 9  0obj")) {
      byte[] hidden = referringTo9().raw(header + " (hidden) endobj\n").table();
      assertThat(refusal(hidden, LIMITS)).as(header).isEqualTo(PdfRefusal.HIDDEN_OBJECT);
    }
  }

  /** Objeto que não existe vale nulo, e objeto fora da tabela sem referência não é alcançado. */
  @Test
  void anUnknownReferenceIsNullAndAnUnusedObjectIsIgnored() throws IOException {
    assertThat(refusal(referringTo9().table(), LIMITS)).isNull();
    for (String other : List.of("19 0 obj", "9 0 object".replace("obj", "ob"), "90 obj", "9 obj")) {
      assertThat(refusal(referringTo9().raw(other + "\n").table(), LIMITS)).as(other).isNull();
    }
    assertThat(refusal(pdf().body().raw("9 0 obj null endobj\n").table(), LIMITS)).isNull();
  }

  private static HostilePdfs.Writer referringTo9() {
    return pdf().body().object(1, "<</Type/Catalog/Pages 2 0 R/Extra [9 0 R]>>");
  }

  /** A procura vê só o cabeçalho: nada depois dele precisa ser um objeto de verdade. */
  @Test
  void theHiddenObjectIsFoundWithoutBeingRead() throws IOException {
    assertThat(refusal(referringTo9().raw("9 0 obj\n<<<</Length").table(), LIMITS))
        .isEqualTo(PdfRefusal.HIDDEN_OBJECT);
  }

  /** O objeto redefinido numa revisão nova está na tabela; o de antes não conta como escondido. */
  @Test
  void anObjectRedefinedByAnUpdateIsNotHidden() throws IOException {
    byte[] pdf =
        pdf()
            .body()
            .object(1, "<</Type/Catalog/Pages 2 0 R/Extra [4 0 R]>>")
            .object(4, "1")
            .update(4, "2");
    assertThat(refusal(pdf, LIMITS)).isNull();
  }

  /** Marcado como livre e ainda referenciado: um leitor tolerante mostraria o objeto. */
  @Test
  void aFreedObjectStillReferencedIsRefused() throws IOException {
    byte[] pdf =
        pdf()
            .body()
            .object(1, "<</Type/Catalog/Pages 2 0 R/Extra [4 0 R]>>")
            .object(4, "1")
            .free(4)
            .table();
    assertThat(refusal(pdf, LIMITS)).isEqualTo(PdfRefusal.HIDDEN_OBJECT);
  }
}
