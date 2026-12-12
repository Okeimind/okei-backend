package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Trechos do guia docs/dev/tenant-isolation.md que precisam continuar lá. Confere termos-chave na
 * seção certa, sem fixar a frase.
 */
class TenantIsolationGuideTest {

  private static List<String> blocks;
  private static String guide;

  @BeforeAll
  static void readGuide() throws IOException {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    guide =
        Files.readString(
            module.toAbsolutePath().getParent().resolve("docs/dev/tenant-isolation.md"),
            StandardCharsets.UTF_8);
    blocks = Arrays.stream(guide.split("\\n\\s*\\n")).map(String::strip).toList();
  }

  /** O bloco que vem logo depois do bloco que começa com {@code heading}. */
  private static String blockAfter(String heading) {
    for (int i = 0; i < blocks.size() - 1; i++) {
      if (blocks.get(i).startsWith(heading)) {
        return blocks.get(i + 1);
      }
    }
    throw new AssertionError("bloco não encontrado: " + heading);
  }

  @Test
  void costListOfTheTransactionMarkCitesTheCommitRecordInTheWal() {
    String costs = blockAfter("Custos da marca");

    assertThat(costs.lines()).allMatch(line -> line.startsWith("- "));
    assertThat(costs.lines()).anyMatch(line -> line.contains("WAL") && line.contains("commit"));
  }

  @Test
  void limitParagraphCitesThePredictedTransactionIdAsDeliberateContext() {
    assertThat(blocks)
        .filteredOn(block -> block.contains("de propósito"))
        .singleElement()
        .satisfies(limit ->
            assertThat(limit).contains("previsto").contains("vale uma vez").contains("deliberada"));
  }

  /** Texto da seção que começa no título {@code heading}, até o próximo título de mesmo nível. */
  private static String section(String heading) {
    int start = guide.indexOf("\n" + heading + "\n");
    assertThat(start).as("seção %s", heading).isNotNegative();
    int end = guide.indexOf("\n## ", start + 1);
    return end < 0 ? guide.substring(start) : guide.substring(start, end);
  }

  @Test
  void queueSectionDescribesTheQueueRoleTheLeaseTokenTheFunctionsAndTheDeclaredLimit() {
    String queue = section("## Funções de transição da fila");

    assertThat(queue)
        .contains("`app_queue`")
        .contains("Token de lease")
        .contains("`gen_random_uuid()`")
        .contains("`complete_job(")
        .contains("`reschedule_job(")
        .contains("`fail_job(")
        .contains("`app.scope` for `account`")
        .contains("Limite declarado")
        .contains("instante resultante")
        .contains("fila drenada")
        .contains("lock_timeout")
        .contains("`JQ004`")
        .contains("lease vencido")
        .contains("`FOR UPDATE`");
    assertThat(section("## Papéis")).contains("`app_queue`");
  }

  @Test
  void credentialSectionDescribesTheTableTheNullableAccountKeyAndResolveCredential() {
    String credentials = section("## Credenciais de API");

    assertThat(credentials)
        .contains("`api_credential`")
        .contains("`secret_sha256`")
        .contains("`MATCH SIMPLE`")
        .contains("`organization (id)`")
        .contains("`23503`")
        .contains("sem `secret_sha256`")
        .contains("credenciais-de-api.md");
    assertThat(section("## Funções de bootstrap"))
        .contains("`resolve_credential(text)`")
        .contains("Credencial revogada não devolve linha")
        .contains("`expires_at`")
        .contains("`Clock`")
        .contains("estado da organização");
  }

  @Test
  void listSectionNamesBothListsTheFileAndTheStepsToAddAFunction() {
    String list = section("## Lista de funções SECURITY DEFINER");

    assertThat(list)
        .contains("`bootstrap`, com dono `app_bootstrap`")
        .contains("`transition`, com dono `app_queue`")
        .contains("security-definer-functions.txt")
        .contains("Para acrescentar uma função à lista")
        .contains("`BootstrapCatalogIT`");
    assertThat(list.lines().filter(line -> line.matches("\\d+\\. .*"))).hasSize(4);
  }
}
