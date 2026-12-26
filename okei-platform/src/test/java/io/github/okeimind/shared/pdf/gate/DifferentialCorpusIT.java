package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Cada arquivo do corpus é aceito ou recusado do mesmo modo na conferência de entrada, na leitura
 * posterior e na reabertura, e toda recusa tem decisão. O corpus fica fora da árvore; sem a
 * propriedade o teste é pulado.
 */
class DifferentialCorpusIT {

  @Test
  void theAdmissionAndTheLaterUseAgreeAndEveryRefusalHasADecision() throws Exception {
    Path directory = PdfCorpus.configured();
    assumeTrue(directory != null, "Skipped: set " + PdfCorpus.PROPERTY + " to run the corpus");
    PdfCorpus corpus = new PdfCorpus(directory);

    corpus.measure();
    corpus.writeReport();

    corpus.groups.forEach((name, group) ->
        System.out.printf(
            "pdf-corpus group=%s files=%d accepted=%d refused=%s%n",
            name, group.files, group.accepted, group.refusals));
    assertThat(corpus.groups.values().stream().mapToInt(group -> group.files).sum()).isPositive();
    assertThat(corpus.problems).isEmpty();
  }
}
