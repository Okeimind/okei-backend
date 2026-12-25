package io.github.okeimind.ops.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Termos que o guia {@code docs/dev/operador.md} e os outros guias precisam manter sobre o
 * operador, o papel {@code app_ops} e a ferramenta. Confere os termos na seção certa, sem fixar a
 * frase, e que nenhum guia traz chave, senha nem identificador de rastreio.
 */
class OperatorDocsTest {

  private static String guide;
  private static String tenantIsolation;
  private static String localEnvironment;
  private static String readme;

  @BeforeAll
  static void readGuides() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    guide = read(root, "docs/dev/operador.md");
    tenantIsolation = read(root, "docs/dev/tenant-isolation.md");
    localEnvironment = read(root, "docs/dev/ambiente-local.md");
    readme = read(root, "README.md");
  }

  private static String read(Path root, String path) throws IOException {
    return Files.readString(root.resolve(path), StandardCharsets.UTF_8);
  }

  /** Texto da seção {@code ## heading} até a próxima seção de mesmo nível. */
  private static String section(String document, String heading) {
    int start = document.indexOf("\n## " + heading + "\n");
    assertThat(start).as("section " + heading).isNotNegative();
    int end = document.indexOf("\n## ", start + 4);
    return end < 0 ? document.substring(start) : document.substring(start, end);
  }

  @Test
  void registrationAndBootstrapAreDescribed() {
    assertThat(section(guide, "Operadores"))
        .contains("register-operator --bootstrap")
        .contains("created_by")
        .contains("status_changed_at", "status_changed_by")
        .contains("tabela vazia")
        .contains("último operador ativo")
        .contains("trava consultiva")
        .contains("pg_try_advisory_xact_lock")
        .contains("sem gravar nada")
        .contains("índice único parcial")
        .contains("`created_by <> id`")
        .contains("`status_changed_at >= created_at`")
        .contains("A regra do último operador ativo é da ferramenta, sem gatilho no banco")
        .contains("consegue inativar todos")
        .contains("o `--bootstrap` não serve, porque a tabela não está vazia")
        .contains(
            "reativar um operador por SQL com a credencial do `app_ops`, ou com o administrador do banco");
  }

  @Test
  void identityAndItsLimitInTheFirstMilestoneAreDeclared() {
    assertThat(section(guide, "Identidade exigida"))
        .contains("--operator <id>")
        .contains("OperatorIdentity")
        .contains("FOR SHARE")
        .contains("Não há cache")
        .contains("operator_refused")
        .contains("identifica o operador, mas não o autentica")
        .contains("pode se declarar outro operador ativo")
        .contains("custódia da credencial do `app_ops`")
        .contains("autenticação forte")
        .contains("O que a credencial do `app_ops` permite por SQL direto")
        .contains("desativar e reativar organização sem evento de trilha")
        .contains("gravar evento encadeado com qualquer tipo de ator");
  }

  @Test
  void opsRoleAndItsMatrixArePointedTo() {
    assertThat(section(guide, "Papel app_ops"))
        .contains("BYPASSRLS", "RlsCatalogIT", "open_tenant_context");
    assertThat(section(tenantIsolation, "Operadores e o papel app_ops"))
        .contains("`SELECT (id, status)`, `INSERT (id, name, created_at)`, `UPDATE (status)`")
        .contains("sem `SELECT`, `UPDATE` nem `DELETE`")
        .contains("`UPDATE (status, status_changed_at, status_changed_by)`")
        .contains("`UPDATE (last_seq, last_hash)`")
        .contains("Nenhum `DELETE`, nenhum `TRUNCATE`")
        .contains("WITH CHECK");
  }

  @Test
  void profileAndTheSixCommandsAreDescribed() {
    assertThat(section(guide, "Perfil ops"))
        .contains("spring.main.web-application-type=none")
        .contains("`api`, `worker`, `seal` ou `validator`")
        .contains("app_ops")
        .contains("okei.environment")
        .contains("saída de erro");
    String commands = section(guide, "Comandos");
    for (String command :
        List.of(
            "register-operator",
            "deactivate-operator",
            "create-organization",
            "issue-organization-credential",
            "deactivate-organization",
            "reactivate-organization")) {
      assertThat(commands).contains("`" + command + "`");
    }
  }

  @Test
  void outputChainAndStatusChangesAreDescribed() {
    assertThat(section(guide, "Saída"))
        .contains("depois do `COMMIT`")
        .contains("uma vez")
        .contains("Organização:", "Credencial:", "Chave:")
        .contains("SQLSTATE")
        .contains("Failing row contains")
        .contains("sai com 7")
        .contains("a credencial continua ativa")
        .contains("inteira, em parte ou não ter chegado")
        .contains("revogue a credencial pelo `key_id`")
        .contains("`erro: output_failed`")
        .contains("`key_id`")
        .contains("Se a conexão com o banco cair durante o `COMMIT`");
    assertThat(section(guide, "Cadeia da organização"))
        .contains("scope_type = organization")
        .contains("account_id` nulo")
        .contains("organization.created", "credential.created")
        .contains("organization.deactivated", "organization.reactivated");
    assertThat(section(guide, "Desativação e reativação"))
        .contains("`UPDATE (status)`")
        .contains("cada ambiente")
        .contains("mesma transação")
        .contains("switchScope")
        .contains("SET CONSTRAINTS public.audit_event_head_covers IMMEDIATE")
        .contains("Outra restrição adiada não é antecipada")
        .contains("403")
        .contains("16 segundos");
    assertThat(section(guide, "Regras de build"))
        .contains("ArchitectureTest")
        .contains("dois saltos")
        .contains("lambda")
        .contains("interface injetada")
        .contains("`OkeiApplication` e `OpsTool`");
    assertThat(section(guide, "Ferramenta interna nova"))
        .contains("OperatorIdentity")
        .contains("on_behalf_of");
  }

  @Test
  void organizationRowLockNameRuleAndPasswordOutsideTheShellHistoryAreDescribed() {
    assertThat(section(guide, "Organização e credencial de organização"))
        .contains("`FOR NO KEY UPDATE`")
        .contains("`FOR KEY SHARE`")
        .contains("relê o estado confirmado");
    assertThat(section(guide, "Comandos"))
        .contains("nenhum caractere de controle")
        .contains("espaço de largura zero")
        .contains("Marca combinante")
        .contains("braile vazio")
        .contains("nomes persas que o usam e emojis compostos são recusados")
        .contains("7 quando o comando gravou e a saída padrão falhou");
    assertThat(section(guide, "Como rodar"))
        .contains("histórico do shell")
        .contains("read -rs SPRING_DATASOURCE_PASSWORD")
        .contains("permissão 600")
        .doesNotContain("SPRING_DATASOURCE_PASSWORD=<");
    assertThat(localEnvironment)
        .contains("Só o `ops` recebe a `OKEI_DB_OPS_PASSWORD`")
        .doesNotContain("inclusive a do `app_ops`");
  }

  @Test
  void otherGuidesNameTheRoleAndTheTool() {
    assertThat(localEnvironment).contains("OKEI_DB_OPS_PASSWORD").contains("app_ops");
    assertThat(tenantIsolation).contains("| `app_ops` |");
    assertThat(readme).contains("| `ops` |").contains("V22__operator_and_ops_role.sql");
  }

  /** Nenhum guia traz chave, senha nem identificador de rastreio da especificação privada. */
  @Test
  void guidesCarryNoKeyNoSecretAndNoTraceIdentifier() {
    Pattern key = Pattern.compile("ak_(live|test)_[0-9a-f]{32}\\.[A-Za-z0-9_-]{10,}");
    Pattern trace =
        Pattern.compile(
            "\\b(FR|NFR|CON|DP|ADR|OQ|ARCH|CRIT)-[0-9]|\\bOKEI-[0-9]|\\b[Ss]tor(y|ies)\\b");
    Pattern password = Pattern.compile("(?i)(password|senha)\\s*[:=]\\s*\\S{8,}");
    for (String document : List.of(guide, tenantIsolation, localEnvironment)) {
      assertThat(document).doesNotContainPattern(key).doesNotContainPattern(password);
    }
    assertThat(guide).doesNotContainPattern(trace);
  }
}
