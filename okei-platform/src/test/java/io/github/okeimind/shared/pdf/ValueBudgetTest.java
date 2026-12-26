package io.github.okeimind.shared.pdf;

import static io.github.okeimind.shared.pdf.TestPdfs.pdf;
import static io.github.okeimind.shared.pdf.TestPdfs.refusal;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;

/** Quanto cada valor pesa na memória estimada. O {@code PdfMemoryEstimateIT} confere com a real. */
class ValueBudgetTest {

  private static final int COUNT = 1_000;

  /** As cópias do último texto lido, divididas pela quantidade. */
  private static final Offset<Double> LAST_TEXT = Offset.offset(3.0);

  private static byte[] list(IntFunction<String> value) {
    return pdf()
        .body()
        .object(
            4,
            "[" + IntStream.range(0, COUNT).mapToObj(value).collect(Collectors.joining(" ")) + "]")
        .table();
  }

  private static boolean fits(byte[] content, long memory) throws IOException {
    PdfRefusal refusal =
        refusal(content, new PdfLimits(1, 20, 1_000_000, memory, 1 << 20, 1 << 20, 4, 8));
    assertThat(refusal).isIn(null, PdfRefusal.LIMIT_EXCEEDED);
    return refusal == null;
  }

  /** A menor memória com que o arquivo abre. */
  private static long cost(byte[] content) throws IOException {
    long refused = 1;
    long accepted = 1L << 30;
    assertThat(fits(content, accepted)).isTrue();
    while (accepted - refused > 1) {
      long middle = (accepted + refused) / 2;
      if (fits(content, middle)) {
        accepted = middle;
      } else {
        refused = middle;
      }
    }
    return accepted;
  }

  private static double perValue(IntFunction<String> value) throws IOException {
    return (double) (cost(list(value)) - cost(pdf().body().object(4, "[]").table())) / COUNT;
  }

  @Test
  void aRepeatedNameWeighsOnlyThePlaceItTakes() throws IOException {
    assertThat(perValue(i -> "/Same")).isLessThan(12);
    assertThat(perValue(i -> "/Own" + i)).isGreaterThan(200);
  }

  @Test
  void aSharedIntegerWeighsOnlyThePlaceItTakes() throws IOException {
    assertThat(perValue(i -> "256")).isEqualTo(perValue(i -> "0")).isLessThan(12);
    for (String own : new String[] {"257", "-1", "99999999999", "4294967296"}) {
      assertThat(perValue(i -> own)).as(own).isGreaterThan(40);
    }
  }

  /** Os dois números são descartados, e o objeto da tabela já foi contado na entrada dele. */
  @Test
  void aReferenceDropsItsNumbers() throws IOException {
    assertThat(perValue(i -> "3 0 R")).isEqualTo(30);
    assertThat(perValue(i -> "3000 0 R")).isGreaterThan(150);
    assertThat(perValue(i -> "3 1 R")).isGreaterThan(150);
  }

  @Test
  void onlyTheTwoNumbersOfTheReferenceAreDropped() throws IOException {
    double number = perValue(i -> "3000");
    double listed = perValue(i -> "3 0 R");
    assertThat(perValue(i -> "3000 3 0 R")).isEqualTo(number + listed);
    assertThat(perValue(i -> "<</A 3000/B 3 0 R>>"))
        .isGreaterThan(perValue(i -> "<</A 0/B 3 0 R>>") + number - 12);
    // Um dos números está no vetor de fora, e os dois continuam na memória até a recusa.
    long memory = cost(list(i -> "3000 [3000]"));
    assertThat(
            refusal(
                list(i -> "3000 [3000 R]"),
                new PdfLimits(1, 20, 1_000_000, memory, 1 << 20, 1 << 20, 4, 8)))
        .isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
  }

  /** O objeto 300 está na tabela, e a referência a ele não soma nada que esconda o desconto. */
  @Test
  void theNumberOutsideTheArrayIsNotDroppedByAReferenceInside() throws IOException {
    long memory = cost(listWith300(i -> "300 [0]"));
    assertThat(
            refusal(
                listWith300(i -> "300 [0 R]"),
                new PdfLimits(1, 20, 1_000_000, memory, 1 << 20, 1 << 20, 4, 8)))
        .isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
  }

  private static byte[] listWith300(IntFunction<String> value) {
    String values = IntStream.range(0, COUNT).mapToObj(value).collect(Collectors.joining(" "));
    return pdf().body().object(4, "[" + values + "]").object(300, "0").table();
  }

  @Test
  void textWeighsByItsLength() throws IOException {
    double empty = perValue(i -> "()");
    assertThat(perValue(i -> "(" + "a".repeat(500) + ")")).isCloseTo(empty + 500, LAST_TEXT);
    assertThat(perValue(i -> "(" + "\\)".repeat(250) + ")")).isCloseTo(empty + 500, LAST_TEXT);
    assertThat(perValue(i -> "(a(b)c)")).isCloseTo(empty + 5, LAST_TEXT);
    assertThat(perValue(i -> "<" + "aa".repeat(250) + ">")).isCloseTo(empty + 500, LAST_TEXT);
    assertThat(perValue(i -> "0." + "1".repeat(500)))
        .isCloseTo(perValue(i -> "0.1") + 499, LAST_TEXT);
  }

  @Test
  void anArrayAndADictionaryWeighMoreThanWhatTheyHold() throws IOException {
    assertThat(perValue(i -> "[]")).isGreaterThan(140);
    assertThat(perValue(i -> "<<>>")).isGreaterThan(200);
    assertThat(perValue(i -> "<</A 0/B 0>>") - perValue(i -> "<</A 0>>")).isGreaterThan(50);
  }

  /** O PDFBox chega a ter cinco cópias do texto, e a recusa vem antes da primeira. */
  @Test
  void theCopiesOfALongTextAreCountedBeforeItIsRead() throws IOException {
    String text = "a".repeat(100_000);
    for (String value :
        new String[] {"(" + text + ")", "<" + text + ">", "/" + text, "1".repeat(100_000)}) {
      byte[] content = pdf().body().object(4, value).table();
      assertThat(cost(content)).as(value.substring(0, 2)).isBetween(500_000L, 530_000L);
    }
  }

  /** O que o PDFBox guarda descomprimido enquanto lê conta junto com os valores. */
  @Test
  void whatTheLibraryKeepsDecodedIsCounted() throws IOException {
    int size = 300_000;
    byte[] spaces = HostilePdfs.deflate(new byte[0], " ", size);
    assertThat(cost(HostilePdfs.objectStreamBomb(size))).as("object stream").isGreaterThan(size);
    assertThat(cost(HostilePdfs.referenceStreamBomb(size)))
        .as("references")
        .isGreaterThan(2 * size);
    assertThat(cost(pdf().body().stream(4, "/Filter/FlateDecode", spaces).table()))
        .as("content of one filter")
        .isLessThan(size / 10);
    assertThat(cost(pdf().body().stream(4, "/Filter[/FlateDecode/LZWDecode]", spaces).table()))
        .as("content of two filters")
        .isGreaterThan(size);
    String predictor = "/Filter/FlateDecode/DecodeParms<</Predictor 12/Columns " + size + ">>";
    assertThat(cost(pdf().body().stream(4, predictor, spaces).table()))
        .as("two rows of the predictor")
        .isGreaterThan(2 * size);
  }

  /** A quantidade só limita o tempo: valores baratos cabem na memória e param nela. */
  @Test
  void theNumberOfValuesIsLimitedApart() throws IOException {
    byte[] content = list(i -> "0");
    assertThat(refusal(content, new PdfLimits(1, 20, 1_100, 1 << 20, 1, 1, 4, 8))).isNull();
    assertThat(refusal(content, new PdfLimits(1, 20, 1_000, 1 << 20, 1, 1, 4, 8)))
        .isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
  }
}
