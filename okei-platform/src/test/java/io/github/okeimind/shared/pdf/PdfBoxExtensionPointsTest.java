package io.github.okeimind.shared.pdf;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.util.Version;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * O que a leitura limitada supõe do interior do PDFBox. Uma versão nova quebra este teste de
 * propósito: antes de trocar o número, rode o {@code PdfSixBombsIT}, leia no fonte se todo fluxo do
 * arquivo ainda nasce em {@code parseCOSStream}, se todo valor passa por {@code parseDirObject} e
 * onde os nomes ficam guardados, e procure caminho novo que descomprima ou aloque por fora deles.
 */
@Timeout(120)
class PdfBoxExtensionPointsTest {

  private static final PdfLimits LIMITS =
      new PdfLimits(500, 300_000, 5_000_000, 160L << 20, 16 << 20, 64L << 20, 4, 64);

  @Test
  void theReviewedVersionIsTheOneInUse() {
    assertThat(Version.getVersion()).isEqualTo("3.0.8");
  }

  /** A limpeza apaga os nomes dos arquivos e deixa as constantes, que o PDFBox compara com ==. */
  @Test
  void theCleanupForgetsFileNamesAndKeepsTheConstants() throws Exception {
    open(HostilePdfs.ownNames("forgotten", 10), LIMITS);

    assertThat(names()).doesNotContainValue(COSName.TYPE);
    assertThat(names().values()).noneMatch(name -> name.getName().startsWith("forgotten"));
    assertThat(COSName.getPDFName("Type")).isSameAs(COSName.TYPE);
    assertThat(COSName.getPDFName("DeviceRGB")).isSameAs(COSName.DEVICERGB);
  }

  /** Mil arquivos com nomes próprios, aceitos ou recusados: nada fica no mapa. */
  @ParameterizedTest
  @ValueSource(ints = {1_000_000, 100})
  void aThousandFilesLeaveNoNameBehind(int values) throws Exception {
    PdfLimits limits = new PdfLimits(500, 300_000, values, 160L << 20, 16 << 20, 64L << 20, 4, 64);
    int refused = 0;
    for (int i = 0; i < 1000; i++) {
      refused += open(HostilePdfs.ownNames("file" + i + "x", 200), limits) ? 0 : 1;
    }
    assertThat(refused).isEqualTo(values == 100 ? 1000 : 0);
    assertThat(names().values()).noneMatch(name -> name.getName().startsWith("file"));
  }

  /**
   * Quatro threads que sempre têm documento aberto ao mesmo tempo, com o mapa de verdade: a limpeza
   * pendente abre o instante sem documento, o mapa não cresce sem fim e toda leitura dá o resultado
   * certo.
   */
  @Test
  void underContinuousLoadTheMapStaysBoundedAndTheResultsAreRight() throws Exception {
    AtomicInteger largest = new AtomicInteger();
    int namesPerFile = 20_000;
    int files = 60;
    List<Callable<Boolean>> work = new ArrayList<>();
    for (int thread = 0; thread < 4; thread++) {
      String prefix = "load" + thread + "x";
      work.add(() -> {
        boolean right = true;
        for (int i = 0; i < files; i++) {
          right &= open(HostilePdfs.ownNames(prefix + i + "x", namesPerFile), LIMITS);
          largest.accumulateAndGet(names().size(), Math::max);
        }
        return right;
      });
    }
    try (ExecutorService threads = Executors.newFixedThreadPool(4)) {
      for (Future<Boolean> result : threads.invokeAll(work)) {
        assertThat(result.get()).isTrue();
      }
    }
    // Sem limpeza seriam 4.800.000 nomes. O teto pendente mais um arquivo por thread cabe na
    // metade.
    assertThat(largest.get()).isLessThan(4 * files * namesPerFile / 2);
    assertThat(names().values()).noneMatch(name -> name.getName().startsWith("load"));
  }

  /** Abre e lê tudo; devolve se foi aceito com a página dele. */
  private static boolean open(byte[] pdf, PdfLimits limits) throws IOException {
    try (BoundedPdf opened =
        BoundedPdf.open(
            new RandomAccessReadBuffer(pdf),
            limits,
            IOUtils.createMemoryOnlyStreamCache(),
            HostilePdfs.CLEANUP)) {
      opened.checkWholeFile();
      return opened.pages().size() == 1
          && COSName.CATALOG.equals(
              opened.document().getDocumentCatalog().getCOSObject().getCOSName(COSName.TYPE));
    } catch (PdfRefusedException e) {
      return false;
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<?, COSName> names() throws ReflectiveOperationException {
    Field map = COSName.class.getDeclaredField("nameMap");
    map.setAccessible(true);
    return (Map<?, COSName>) map.get(null);
  }
}
