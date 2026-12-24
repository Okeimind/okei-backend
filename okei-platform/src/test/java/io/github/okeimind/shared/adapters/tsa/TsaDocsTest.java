package io.github.okeimind.shared.adapters.tsa;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * O guia {@code docs/dev/tsa.md} manda o tratador de job chamar a TSA na segunda fase, sem
 * transação e sem conexão, e não ensina mais a suspender a transação do job.
 */
class TsaDocsTest {

  private static String guide() throws IOException {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    return Files.readString(
        module.toAbsolutePath().getParent().resolve("docs/dev/tsa.md"), StandardCharsets.UTF_8);
  }

  private static String withoutTransactionSection() throws IOException {
    String guide = guide();
    int start = guide.indexOf("\n### Sem transação do banco\n");
    assertThat(start).isNotNegative();
    return guide.substring(start, guide.indexOf("\n## ", start));
  }

  @Test
  void jobHandlerCallsTheTsaInTheSecondPhase() throws IOException {
    assertThat(withoutTransactionSection())
        .contains("`PhasedJobHandler`", "`call`, a segunda das três fases")
        .contains("sem transação e sem conexão do pool", "`docs/dev/jobs.md`");
  }

  @Test
  void callDeadlineComesFromTheTsaProperties() throws IOException {
    assertThat(withoutTransactionSection())
        .contains("`okei.tsa.connect-timeout`", "`okei.tsa.read-timeout`", "`okei.jobs.lease`");
  }

  @Test
  void guideNoLongerTeachesToSuspendTheTransactionOfTheJob() throws IOException {
    assertThat(withoutTransactionSection()).doesNotContain("NOT_SUPPORTED", "TransactionTemplate");
    assertThat(guide()).doesNotContain("PROPAGATION_NOT_SUPPORTED");
  }
}
