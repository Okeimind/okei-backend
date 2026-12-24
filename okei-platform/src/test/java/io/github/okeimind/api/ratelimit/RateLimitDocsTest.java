package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * O que o guia docs/dev/rate-limit.md precisa declarar sobre os tetos da tabela e a métrica.
 * Confere termos-chave na seção certa, sem fixar a frase.
 */
class RateLimitDocsTest {

  private static String guide;

  @BeforeAll
  static void readGuide() throws IOException {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    guide =
        Files.readString(
            module.toAbsolutePath().getParent().resolve("docs/dev/rate-limit.md"),
            StandardCharsets.UTF_8);
  }

  @Test
  void newKeyCeilingIsDeclaredPerMinuteAndPerInstance() {
    assertThat(section("## Teto de linhas novas por endereço"))
        .contains("`max-new-buckets-per-minute` (1.000)")
        .contains("cada instância")
        .contains("por classe")
        .contains("`result=local_full`")
        .contains("K vezes o teto");
  }

  @Test
  void expiredRowsAreDeletedByAnotherJob() {
    assertThat(section("## Teto de linhas novas por endereço"))
        .contains("linhas vencidas são apagadas por outro job");
  }

  @Test
  void keyIdCeilingIsDeclaredApproximateAcrossInstances() {
    assertThat(section("### Teto de baldes por `key_id`"))
        .contains("(100.000)")
        .contains("Com várias instâncias, o teto é aproximado")
        .contains("`okei.ratelimit.auth-failures.per-key-id.max-new-buckets-per-minute` (1.000)")
        .contains("até 1.000 linhas por instância além da que conta")
        .contains("`okei.api.rate-limit.pool-size` menos 1");
  }

  @Test
  void everyDecisionResultIsInTheClosedListOfTheGuide() {
    String list =
        guide
            .lines()
            .filter(line -> line.contains("`okei.ratelimit.decision`"))
            .filter(line -> line.contains("lista fechada"))
            .findFirst()
            .orElseThrow();

    assertThat(list).contains("`queue_full`", "`table_full`", "`local_full`");
  }

  /** O texto entre o título {@code heading} e o próximo título, de qualquer nível. */
  private static String section(String heading) {
    int start = guide.indexOf("\n" + heading + "\n");
    assertThat(start).as("section %s", heading).isNotNegative();
    int end = guide.indexOf("\n#", start + heading.length() + 1);
    return end < 0 ? guide.substring(start) : guide.substring(start, end);
  }
}
