package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.okeimind.shared.pdf.HostilePdfs;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** O critério da medida: toda recusa é lida, e cada produtor tem o mínimo de arquivos. */
class FalsePositiveMeasureRecordTest {

  private static final byte[] REFUSED = HostilePdfs.ascii("%PDF-1.7\nnot a document");

  @TempDir private Path directory;

  @BeforeEach
  void oneProducerWithTheFewestFiles() throws IOException {
    Path producer = Files.createDirectory(directory.resolve("produtor"));
    for (int i = 0; i < PdfCorpus.FEWEST_PER_PRODUCER; i++) {
      Files.write(producer.resolve(i + ".pdf"), HostilePdfs.ownNames("c" + i, 3));
    }
    Files.writeString(
        directory.resolve(PdfCorpus.PRODUCERS), "produtor\tmedido\nscanner\tnao-medido\n");
  }

  private PdfCorpus measured() throws IOException {
    PdfCorpus corpus = new PdfCorpus(directory);
    corpus.measure();
    corpus.writeReport();
    return corpus;
  }

  private void classify(String line) throws IOException {
    Files.writeString(directory.resolve("classificacao.tsv"), line + "\n");
  }

  @Test
  void anAcceptedCorpusHasACompleteReport() throws IOException {
    PdfCorpus corpus = measured();
    assertThat(corpus.problems).isEmpty();
    assertThat(corpus.reportProblems()).isEmpty();
    assertThat(corpus.groups.get("produtor").accepted).isEqualTo(20);
  }

  @Test
  void aRefusalNeedsAClassAndALegitimateFileNeedsADecisionToo() throws Exception {
    Files.write(directory.resolve("produtor/refused.pdf"), REFUSED);
    String sha256 = Digests.sha256(TestPdfGate.inMemory(REFUSED).finish());
    assertThat(measured().problems).singleElement().asString().contains(sha256, "MALFORMED");

    for (String undecided : new String[] {"", "\tlegitimo", "\tlegitimo\t ", "\toutra\tsim"}) {
      classify(sha256 + undecided);
      assertThat(measured().problems).as(undecided).hasSize(1);
    }
    for (String decided :
        new String[] {"\tambiguo", "\thostil", "\tlegitimo\trecusa declarada no guia"}) {
      classify(sha256 + decided);
      assertThat(measured().problems).as(decided).isEmpty();
    }
  }

  @Test
  void aProducerWithFewFilesOrOutOfTheReportIsNotMeasured() throws IOException {
    Files.delete(directory.resolve("produtor/0.pdf"));
    assertThat(measured().reportProblems()).containsExactly("too few files: produtor");

    Files.createDirectory(directory.resolve("outro"));
    assertThat(new PdfCorpus(directory).reportProblems()).contains("not in the report: outro");
    Files.delete(directory.resolve(PdfCorpus.REPORT));
    assertThat(new PdfCorpus(directory).reportProblems()).containsExactly("no report");
  }

  @Test
  void theConfiguredCorpusHasACompleteReport() throws IOException {
    Path configured = PdfCorpus.configured();
    assumeTrue(configured != null, "Skipped: set " + PdfCorpus.PROPERTY + " to check the report");
    assertThat(new PdfCorpus(configured).reportProblems()).isEmpty();
  }
}
