package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Termos-chave do guia {@code docs/dev/prazos-do-banco.md}, na seção certa: a tabela dos prazos, o
 * que a subida recusa, o banco sem responder, o {@code COMMIT} sem resposta e o que mudar junto. Os
 * valores esperados ficam escritos aqui.
 */
class DatabaseTimeoutsDocsTest {

  private static Path root;
  private static String guide;

  @BeforeAll
  static void readGuide() throws IOException {
    root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    guide = read("docs/dev/prazos-do-banco.md");
  }

  private static String read(String file) throws IOException {
    return Files.readString(root.resolve(file), StandardCharsets.UTF_8);
  }

  private static String section(String heading) {
    int start = guide.indexOf("\n" + heading + "\n");
    assertThat(start).as("section " + heading).isNotNegative();
    String marker = "\n" + heading.substring(0, heading.indexOf(' ') + 1);
    int end = guide.indexOf(marker, start + heading.length());
    return end < 0 ? guide.substring(start) : guide.substring(start, end);
  }

  @Test
  void tableHasTheTimeoutsOfEveryPool() {
    assertThat(section("## Prazos de cada pool"))
        .contains("| `app_api` | 10 s | 15 s | 2 s | 3 s | 2 s + 1 s |")
        .contains("| `app_api` | 150 ms | 1 s | 1 s | 1 s | 250 ms + 250 ms |")
        .contains("| `app_worker` | 30 s | 40 s | 5 s | 6 s | 5 s + 1 s |")
        .contains("| `app_seal` | 10 s | 15 s | 2 s | 3 s | 5 s + 1 s |")
        .contains("| `app_validator` | 2 s | 5 s | 2 s | 3 s | 2 s + 1 s |")
        .contains("| `app_ops` | 60 s | 90 s | 5 s | 6 s | 10 s + 1 s |")
        .contains("| `ks_app` | 3 s | 5 s | 2 s | 3 s | 2 s + 1 s |")
        .contains("| `ks_maintainer` | 30 s | 40 s | 5 s | 6 s | 5 s + 1 s |")
        .contains("é a espera mais uma validação", "ele chega a 3 s, antes dos 15 s da resposta")
        .contains("`idle_in_transaction_session_timeout` de 30 s", "`lock_timeout` de 1 s")
        .contains("não têm prazo de resposta", "O prazo total da migração é de quem implanta");
  }

  @Test
  void serverTimeoutIsAMigrationAndTheClientTimeoutFollowsIt() {
    assertThat(section("## Onde mudar um prazo"))
        .contains("O prazo do servidor é migração, e não propriedade")
        .contains("pede uma migração nova e, junto, o `socketTimeout` do pool dele")
        .contains("`okei.api.rate-limit.connect-timeout`", "`okei.keystore.maintenance`")
        .contains("terminam antes de os processos subirem")
        .contains("o papel é do cluster inteiro", "terminar a cadeia do segundo banco")
        .contains("concessão de `ADMIN` sobre os papéis de runtime, nos dois bancos");
  }

  @Test
  void startupRefusalsAreListed() {
    assertThat(section("## A conferência na subida"))
        .contains("`connectTimeout`, `socketTimeout` ou `loginTimeout`", "ou declara zero")
        .contains("não tem `statement_timeout` no servidor")
        .contains("não passa do `statement_timeout`")
        .contains("não declara o prazo de validação", "um maior que a espera por conexão")
        .contains("não é um pool do HikariCP")
        .contains("`Refusing to start:`", "sem o valor");
  }

  @Test
  void databaseThatStopsAnsweringHasTheRecoveryAndTheDelayOfTheWorker() {
    assertThat(section("## Quando o banco para de responder"))
        .contains("volta com erro no `socketTimeout`", "sem reiniciar o processo")
        .contains("503 `service_unavailable` com `Retry-After: 1`", "`Idempotency-Key`")
        .contains("código de confirmação atrasa no máximo o `socketTimeout` do `worker`")
        .contains("o job seguinte do lote", "espera uma conexão por até 6 s");
  }

  @Test
  void commitWithoutAnswerHasAnUnknownResult() {
    assertThat(section("### `COMMIT` sem resposta"))
        .contains("o resultado é desconhecido", "`has an unknown commit result`")
        .contains("não faz mais nenhuma chamada ao banco para aquele job")
        .contains("entregue pelo menos uma vez", "todo tratador precisa ser idempotente");
  }

  @Test
  void keyInAPartitionBeingRewrittenFailsFast() {
    assertThat(section("## A chave numa partição em reescrita"))
        .contains("falham em 1 s com o SQLSTATE 55P03", "páginas de 10.000")
        .contains("a gravada no meio pode ficar para a leitura seguinte");
  }

  @Test
  void measurementsHaveTheLimitTheVolumeAndTheTest() {
    assertThat(section("## Onde ficam as medições"))
        .contains("| `ks_maintainer`, na reescrita | 30 s |", "`KeystoreTimeoutMeasureIT`")
        .contains("| 30 s | 443 ms | 10 milhões de chaves |")
        .contains("| `ks_app` | 3 s | 271 ms | 10 milhões de chaves |")
        .contains("| Prova da trilha (`okei.audit.verify.query-timeout`) | 60 s |")
        .contains("`AnchorVerifierTimeoutMeasureIT`")
        .contains("| `app_ops` | 60 s |", "`OpsTimeoutMeasureIT`")
        .contains("A máquina estava calma", "Ainda não há medida no provedor");
  }

  @Test
  void costOfTheRewriteIsDeclaredForACalmAndForABusyMachine() {
    assertThat(section("### O que a reescrita custa a quem usa as chaves"))
        .contains("`KeystoreLockTimeoutMeasureIT`")
        .contains("| 10 milhões de chaves | 536 ms | 951 | 0 | 417 ms |")
        .contains("não prova uma fração menor que 0,1%")
        .contains("Com a máquina ocupada, 503 são esperados", "foi de 5,7 s")
        .contains("`okei.keystore.rewrite.duration`", "**Acima de 1 s:** pode haver 503")
        .contains("**Acima de cerca de 3 s:**", "pode receber dois seguidos")
        .contains("`keystore_rewrite_slow` só dispara acima de 5 s", "sem nenhum aviso");
  }

  /** A concessão que a migração dos prazos pede, nos dois bancos. */
  @Test
  void deploymentGuideHasTheGrantOfTheRuntimeRoles() throws IOException {
    assertThat(read("docs/dev/implantacao-das-migracoes.md"))
        .contains(
            "GRANT app_api, app_worker, app_seal, app_validator, app_ops\n"
                + "  TO okei_admin WITH ADMIN TRUE, SET FALSE, INHERIT FALSE;")
        .contains(
            "GRANT ks_app, ks_maintainer TO okei_keystore_admin"
                + " WITH ADMIN TRUE, SET FALSE, INHERIT FALSE;");
  }

  @Test
  void readmePointsToTheGuide() throws IOException {
    assertThat(read("README.md")).contains("`docs/dev/prazos-do-banco.md`");
  }
}
