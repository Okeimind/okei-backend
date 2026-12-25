package io.github.okeimind.ops.internal.guard;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** O guia dos gatilhos do banco principal diz o que é conferido, como mudar e o que escapa. */
class MainTriggerGuardDocsTest {

  private static String read(String file) throws IOException {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    return Files.readString(
        module.toAbsolutePath().getParent().resolve(file), StandardCharsets.UTF_8);
  }

  private static String section(String title) throws IOException {
    String guide = read("docs/dev/gatilhos-do-banco.md");
    int start = guide.indexOf("\n## " + title + "\n");
    assertThat(start).as("seção " + title).isNotNegative();
    int end = guide.indexOf("\n## ", start + 1);
    return end < 0 ? guide.substring(start) : guide.substring(start, end);
  }

  @Test
  void whatIsChecked() throws IOException {
    assertThat(section("O que é conferido"))
        .contains("27 gatilhos em 16 tabelas", "19 funções", "`MainTriggers`", "`pg_trigger`")
        .contains(
            "`trigger`", "`trigger_function`", "SHA-256 da saída inteira do `pg_get_functiondef`")
        .contains("`proconfig`", "`p_from` e `p_to` trocados", "a definição não o traz")
        .contains("esconde o de qualquer outro papel")
        .contains("`search_path` e `quote_all_identifiers` fixados por `SET LOCAL`")
        .contains("desligado (`D`)", "só em réplica (`R`)", "outro dono", "`app_worker`")
        .contains("`rule`", "`CREATE RULE`", "partição", "`_RETURN` das visões", "`other`")
        .contains("`status_transition_allowed`", "`role`", "`none`", "`has_parameter_privilege`")
        .contains("a `PUBLIC` ou por filiação, em qualquer salto")
        .contains("O estado (`tgenabled`) esperado é `O`")
        .contains(MainTriggerExpectations.TABLES.stream().map(name -> "`" + name + "`").toList());
  }

  @Test
  void whenItRunsAndWhatItPublishes() throws IOException {
    assertThat(section("Quando roda e o que publica"))
        .contains("na subida do `worker`", "`okei.main-trigger-guard.interval`", "24 h")
        .contains("abaixo de 1 h ou acima de 1 dia", "`main-trigger-guard`", "ShedLock")
        .contains("`okei.main.trigger.guard.findings`", "`okei.main.trigger.guard.failures`")
        .contains("`okei.main.trigger.guard.last.success`", "`main_trigger_changed")
        .contains("ainda não está configurada")
        .contains("a série não existe antes da primeira conferência concluída")
        .contains("O 0 só sai de uma rodada que leu os quatro itens")
        .contains("os desvios dos outros saem do mesmo jeito")
        .contains("Fora do modo local, o `worker` não sobe sem a conferência")
        .contains("A rodada que nem começa não conta em `failures`", "com teto de 27 h")
        .contains("`papel` é o que a conferência acusa", "`vem_de`")
        .contains("`spring.autoconfigure.exclude` não a tira", "`MainTriggerGuardJob`");
  }

  @Test
  void howToChangeAFunctionOfTheList() throws IOException {
    assertThat(section("Como mudar um gatilho ou uma função da lista"))
        .contains(
            "traz prontas as linhas do gatilho e da função dele",
            "`MainTriggerExpectations.TABLES`")
        .contains("no mesmo commit", "`MainTriggers`", "`MainTriggerExpectations`")
        .contains("com o SHA-256 da definição nova", "pg_get_functiondef('public.")
        .contains("`MainTriggerCatalogIT`", "lista de exceção", "com o motivo por escrito")
        .contains("`MainTriggers.CALLS`", "citado só num comentário do corpo também reprova")
        .contains("montado em tempo de execução, com `EXECUTE`, escapa");
  }

  @Test
  void whatItDoesNotSee() throws IOException {
    assertThat(section("O que ela não vê"))
        .contains("enquanto um gatilho esteve desligado e foi religado")
        .contains("A janela entre duas rodadas")
        .contains("superusuário", "`session_replication_role = replica`")
        .contains("A janela numa transação só", "Nenhuma outra sessão chega a ver o desvio")
        .contains("`ALTER TABLE ... ALTER COLUMN ... TYPE ... USING`")
        .contains("A troca da tabela por uma cópia")
        .contains("A herança (`INHERITS`), a definição das colunas e as políticas de RLS")
        .contains("As restrições e os grants das mesmas tabelas", "outro esquema")
        .contains("chega ao `app_migrator` a dois saltos ou mais")
        .contains("### Por que não `ENABLE ALWAYS`", "replicação lógica")
        .contains("já é superusuário ou recebeu de um o privilégio");
  }

  /** Cada tabela da lista tem a resposta dela, inclusive as que não têm cobertura. */
  @Test
  void whatCoversEachTableAgainstTheOwnerOfTheDatabase() throws IOException {
    String limits = section("O que ela não vê");
    int start = limits.indexOf("### O que cobre esses casos");
    assertThat(start).isNotNegative();
    String coverage = limits.substring(start, limits.indexOf("\n### ", start));

    assertThat(coverage)
        .contains("`WormVerifier`", "Vale para o evento coberto por um checkpoint")
        .contains("| `outbox_event` | Nada.", "| `control_run` | Nada.")
        .contains("| `notification` | Nada.", "| `api_credential` | Nada.")
        .contains("`signature_field`, `file` | Nada.", "`audit_anchor_halt_ack` | Nada acusa")
        .contains("A verificação completa não é agendada")
        .contains("mede pelo `genTime` da linha do banco, e não por uma data lida da WORM")
        .contains(MainTriggerExpectations.TABLES.stream().map(name -> "`" + name + "`").toList());
  }

  @Test
  void theDeploymentGuideAsksForAnAdministratorThatCannotTurnTheTriggersOff() throws IOException {
    assertThat(read("docs/dev/implantacao-das-migracoes.md"))
        .contains("fora do ambiente local o administrador não pode tê-lo")
        .contains("`SET` ou `ALTER SYSTEM` no parâmetro `session_replication_role`")
        .contains("`main_trigger_changed: table none fails role`", "que ali é esperado");
  }

  /** O comentário da migração admite que o dono desliga o gatilho; os guias apontam para cá. */
  @Test
  void theCommentOfTheMigrationNowHasACheckAtRuntime() throws IOException {
    assertThat(read("docs/dev/gatilhos-do-banco.md"))
        .contains("`V23__control_run.sql` diz isso no comentário")
        .contains("O `worker` confere em execução");
    for (String file : new String[] {"docs/dev/anchor.md", "docs/dev/audit.md", "README.md"}) {
      assertThat(read(file)).as(file).contains("docs/dev/gatilhos-do-banco.md");
    }
    assertThat(read("docs/dev/anchor.md")).doesNotContain("Nada acusa, em execução");
  }
}
