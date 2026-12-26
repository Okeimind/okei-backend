package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.ExpectedRoleMemberships;
import io.github.okeimind.shared.RoleDatabase;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Termos-chave da implantação das migrações que precisam continuar no guia dela, no guia do
 * ambiente local e no README. Confere os termos na seção certa, sem fixar a frase.
 */
class DeploymentDocsTest {

  private static final String GUIDE = "docs/dev/implantacao-das-migracoes.md";
  private static final String RECREATE = "docker compose --env-file .okei-local/ports.env down -v";

  private static String read(String path) throws IOException {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    return Files.readString(
        module.toAbsolutePath().getParent().resolve(path), StandardCharsets.UTF_8);
  }

  /** Texto da seção que começa no título {@code heading}, até o próximo do mesmo nível ou acima. */
  private static String section(String text, String heading) {
    int start = text.indexOf("\n" + heading + "\n");
    assertThat(start).as("seção %s", heading).isNotNegative();
    int level = heading.indexOf(' ');
    int end = text.length();
    for (int depth = 1; depth <= level; depth++) {
      int next = text.indexOf("\n" + "#".repeat(depth) + " ", start + 1);
      end = next < 0 ? end : Math.min(end, next);
    }
    return text.substring(start, end);
  }

  @Test
  void guideListsThePreconditionsOfTheMainAdministrator() throws IOException {
    assertThat(section(read(GUIDE), "## Pré-condições do administrador do banco principal"))
        .contains("| Dono do banco |", "| `CREATEROLE` |", "| `BYPASSRLS` |")
        .contains("`SUPERUSER` não é preciso", "Critério de escolha do ambiente de banco");
  }

  @Test
  void guideListsThePreconditionsOfTheKeystoreAdministrator() throws IOException {
    assertThat(section(read(GUIDE), "## Pré-condições do administrador do keystore"))
        .contains("| Dono do banco do keystore |", "| `CREATEROLE` |")
        .contains("pg_switch_wal", "pg_ls_waldir", "pg_checkpoint")
        .contains("WITH GRANT OPTION")
        .contains("pg_checkpoint TO keystore_admin WITH ADMIN TRUE, INHERIT FALSE, SET FALSE");
  }

  @Test
  void guideSaysWhatTheMigrationsCreateChangeAndOnlyCheck() throws IOException {
    assertThat(section(read(GUIDE), "## O que as migrações fazem com cada papel"))
        .contains("`unique_violation`", "`SUPERUSER`", "`REPLICATION`", "`ALTER ROLE`")
        .contains("role <papel> has the <atributo> attribute", "role <papel> is a member of")
        .contains("`BYPASSRLS`, `CREATEROLE`, `CREATEDB`, ou `LOGIN`")
        .contains("role <papel> lacks the <atributo> attribute; this migration adds it")
        .contains("`ExpectedRoleMemberships`", "A migração não define senha");
  }

  @Test
  void guideListsTheMembershipsOfTheAdministrator() throws IOException {
    String guide = read(GUIDE);

    assertThat(section(guide, "## Filiações do administrador"))
        .contains(
            "| `app_migrator` | `SET TRUE, INHERIT TRUE` |",
            "| `app_bootstrap` | `SET TRUE, INHERIT TRUE` |",
            "| `app_queue` | `SET TRUE, INHERIT TRUE` |",
            "| `ks_migrator` | `SET TRUE, INHERIT TRUE` |")
        .contains("`CREATE` no schema `public`");
  }

  /** O criador sem superusuário fica membro do papel, e a subida não o aceita. */
  @Test
  void guideOnlyAcceptsRolesCreatedByWhoMigratesOrByASuperuser() throws IOException {
    String guide = read(GUIDE);

    assertThat(section(guide, "## Quem pode criar os papéis"))
        .contains("Só o administrador que migra ou um superusuário cria os papéis")
        .contains("com `ADMIN`, e não consegue desfazer", "nenhum processo daquele banco sobe")
        .contains("GRANT app_migrator, app_bootstrap, app_queue TO", "GRANT ks_migrator TO");
    assertThat(guide).doesNotContain("outro administrador que criou", "outro administrador criou");
  }

  /** O recomendado é a senha. A troca do papel é de superusuário e passa todos os papéis donos. */
  @Test
  void guideRecommendsChangingOnlyThePasswordOfTheAdministrator() throws IOException {
    String guide = read(GUIDE);
    String section = section(guide, "## Troca do administrador que migra");

    assertThat(section)
        .contains("O recomendado é manter o papel e trocar só a senha")
        .contains("Num banco gerenciado sem superusuário, só a senha se troca")
        .contains("Trocar o papel é operação de superusuário")
        .contains("em todos os passos", "o `DROP ROLE` dele apaga as concessões")
        .contains("sem implantação no meio")
        .contains("A subida dos processos não acusa")
        .contains("é o único membro dos papéis donos, e quem é membro dele")
        .containsSubsequence(
            "GRANT app_migrator, app_bootstrap, app_queue TO administrador_novo",
            "ALTER DATABASE nome_do_banco OWNER TO administrador_novo",
            "ALTER TABLE public.flyway_schema_history OWNER TO administrador_novo",
            "DROP ROLE administrador_antigo",
            "confira que ele assume cada papel dono");
    for (RoleDatabase database : RoleDatabase.values()) {
      assertThat(section).contains(database.migrationRoleProperty());
      for (String owner : ExpectedRoleMemberships.ownerRoles(database)) {
        assertThat(section)
            .contains("SET ROLE " + owner + ";")
            .containsPattern("GRANT [^;]*" + owner + "[^;]* TO administrador_novo WITH SET TRUE");
      }
    }
    assertThat(section(guide, "## Quando a migração falha"))
        .contains("permission denied to set role", "GRANT <papel> TO <administrador> WITH SET")
        .contains("role <administrador> lacks the SET option on role app_queue; grant it before");
  }

  /**
   * No keystore, o administrador antigo só sai depois que os direitos de WAL passam ao novo e ao
   * {@code ks_maintainer}, e o {@code DROP OWNED} os tiraria sem aviso.
   */
  @Test
  void guideMovesTheWalRightsBeforeDroppingTheAdministratorOfTheKeystore() throws IOException {
    String section = section(read(GUIDE), "## Troca do administrador que migra");
    String keystore = section.substring(section.indexOf("No keystore, como superusuário"));

    assertThat(keystore)
        .containsSubsequence(
            "GRANT ks_migrator TO administrador_novo",
            "ALTER TABLE public.flyway_schema_history OWNER TO administrador_novo;",
            "pg_switch_wal() TO administrador_novo WITH GRANT OPTION;",
            "pg_ls_waldir() TO administrador_novo WITH GRANT OPTION;",
            "GRANT pg_checkpoint TO administrador_novo WITH ADMIN TRUE, INHERIT FALSE, SET FALSE;",
            "Se a V8 já foi aplicada",
            "pg_switch_wal() TO ks_maintainer;",
            "pg_ls_waldir() TO ks_maintainer;",
            "GRANT pg_checkpoint TO ks_maintainer;",
            "pg_switch_wal() FROM administrador_antigo CASCADE;",
            "pg_ls_waldir() FROM administrador_antigo CASCADE;",
            "REVOKE pg_checkpoint FROM administrador_antigo CASCADE;",
            "DROP ROLE administrador_antigo;")
        .contains("não use `DROP OWNED BY administrador_antigo`")
        .contains("tira os três direitos do `ks_maintainer`", "a subida dos processos não acusa")
        .contains("também apaga a tabela `flyway_schema_history`");
  }

  /** A consulta e o comando rodam no {@code RoleMembershipStartupIT}; aqui, o texto e a lista. */
  @Test
  void guideShowsWhoGrantedAMembershipAndHowToRevokeIt() throws IOException {
    String guide = read(GUIDE);
    String section = section(guide, "### Quem concedeu uma filiação");

    assertThat(section)
        .contains("só tira a concessão de quem o roda", "quem.oid = m.grantor")
        .contains("REVOKE papel_concedido FROM papel_membro GRANTED BY quem_concedeu CASCADE;")
        .contains("não tira a filiação automática de quem criou o papel")
        .contains("papel interno do ambiente", "Por isso a consulta roda antes dessa escolha")
        .contains("OR papel.rolname = 'administrador_que_migra'")
        .contains("tem o poder dele e alcança por ele os papéis donos, e a subida não recusa")
        .contains(
            "Confira os membros do administrador antes de escolher o ambiente de banco e a cada")
        .contains("direta ou por outro papel, impede a subida");
    assertThat(quoted(section, "papel.rolname IN \\(([^)]*)\\)"))
        .containsExactlyInAnyOrderElementsOf(
            Stream.of(RoleDatabase.values())
                .flatMap(database -> ExpectedRoleMemberships.ownerRoles(database).stream())
                .toList());
    assertThat(quoted(section, "membro.rolname IN \\(([^)]*)\\)"))
        .containsExactlyInAnyOrderElementsOf(ExpectedRoleMemberships.all().keySet());
    assertThat(section(guide, "## Pré-condições do administrador do banco principal"))
        .contains("nenhum papel interno do ambiente", "Quem concedeu uma filiação");
  }

  private static List<String> quoted(String text, String list) {
    Matcher found = Pattern.compile(list).matcher(text);
    assertThat(found.find()).as(list).isTrue();
    return Pattern.compile("'(\\w+)'")
        .matcher(found.group(1))
        .results()
        .map(name -> name.group(1))
        .toList();
  }

  @Test
  void guideAsksForCustodyOfTheAdministratorCredential() throws IOException {
    assertThat(section(read(GUIDE), "### Custódia da credencial do administrador"))
        .contains("permanentes", "`SECURITY DEFINER`", "`resolve_credential`", "`claim_jobs`")
        .contains("O controle é a custódia");
  }

  /** A consulta e os comandos rodam no {@code ManagedAdminMigrationIT}; aqui, a lista de papéis. */
  @Test
  void guideListsTheRolesToKeepAfterALeakedCredential() throws IOException {
    String section = section(read(GUIDE), "### Suspeita de vazamento da credencial");
    List<String> lists =
        Pattern.compile("ARRAY\\[([^\\]]*'app_api'[^\\]]*)\\]")
            .matcher(section)
            .results()
            .map(list -> list.group(1))
            .toList();

    assertThat(lists).as("a consulta e o fim das sessões da aplicação").hasSize(2);
    assertThat(lists)
        .allSatisfy(list ->
            assertThat(Pattern.compile("'(\\w+)'").matcher(list).results().map(r -> r.group(1)))
                .containsExactlyInAnyOrderElementsOf(ExpectedRoleMemberships.all().keySet()));
    assertThat(section).contains("não encerra o acesso", "A aplicação cai junto");
  }

  /** Fora de ordem, o intruso ainda conectado desfaz o passo anterior. */
  @Test
  void guideKeepsTheOrderOfTheStepsAfterALeakedCredential() throws IOException {
    assertThat(section(read(GUIDE), "### Suspeita de vazamento da credencial"))
        .containsSubsequence(
            "1. Troque a senha do administrador",
            "2. Liste os papéis",
            "3. Desative todos os papéis sem explicação numa transação só",
            "encerre as sessões de todos eles",
            "4. Troque a senha de todos os papéis de login da aplicação e, depois, encerre",
            "5. Em cada banco do cluster, veja o que cada papel estranho possui",
            "6. Remova o papel",
            "7. Compare o `pg_dump -s`",
            "8. Repita a lista");
  }

  @Test
  void guideSaysWhatEachFailureMeans() throws IOException {
    assertThat(section(read(GUIDE), "## Quando a migração falha"))
        .contains(
            "does not own database", "role <papel> has the <atributo> attribute", "is a member of")
        .contains("permission denied to create role", "`CREATEROLE` ou `BYPASSRLS`")
        .contains("tuple concurrently updated", "migrar um banco por vez")
        .contains("role ks_maintainer lacks", "pg_monitor", "V9__wal_cycle_grants_check.sql")
        .contains("a chave destruída fica no `pg_wal` sem prazo em tempo")
        .contains("não serve para o keystore");
  }

  @Test
  void guideSaysThatPublishedMigrationsDoNotChange() throws IOException {
    String guide = read(GUIDE);

    assertThat(section(guide, "## Migração publicada não muda"))
        .contains("`MigrationChecksumTest`", "SHA-256", "down -v", "só para essas cinco migrações")
        .contains("maior que a última publicada", "`outOfOrder`");
    assertThat(section(guide, "## Regras para migração nova"))
        .contains("`REVOKE` e `GRANT`", "`OWNER TO`")
        .contains("`pg_has_role(current_user, <dono>, 'SET')`", "`HINT`", "`ADMIN` sobre o dono");
  }

  /** Um privilégio padrão dado antes da V1 vale para toda tabela da cadeia, e ela não o vê. */
  @Test
  void guideAsksForAnEmptyDefaultAclBeforeTheFirstMigration() throws IOException {
    assertThat(section(read(GUIDE), "## Antes da primeira migração de um banco novo"))
        .contains("FROM pg_default_acl", "O `pg_default_acl` precisa estar vazio")
        .contains("FROM pg_db_role_setting", "`ALTER DEFAULT PRIVILEGES`", "`plan_cache_mode`");
  }

  @Test
  void guideSaysWhatEachProcessChecksOnStartup() throws IOException {
    String section = section(read(GUIDE), "## Conferência na subida dos processos");

    assertThat(section)
        .contains("`pg_auth_members`", "`current_user`", "`ExpectedRoleMemberships`")
        .contains("O `current_user`, o `session_user` e o `usename` da própria sessão")
        .contains("não têm filiação nem atributo além dos que a migração dá")
        .contains("Ele precisa ter: sem o atributo", "devolvem vazio, sem erro")
        .contains("O pool principal conecta só com URL, usuário e senha")
        .contains("Se o usuário ou o endereço dos dois for diferente, o `api` não sobe")
        .contains("vazia para todos, menos para o `ks_maintainer`", "só do `pg_checkpoint`")
        .contains("`SUPERUSER`, `BYPASSRLS`, `REPLICATION`, `CREATEROLE` nem `CREATEDB`")
        .contains("`app_migrator`, `app_bootstrap` e `app_queue` no principal, `ks_migrator`")
        .contains("| `okei.database.migration-role` |", "| `okei.keystore.migration-role` |")
        .contains("`spring.autoconfigure.exclude` não a desliga", "Uma concessão feita depois");
    assertThat(section)
        .contains(
            "| `api` | `app_api` | `ks_app` |",
            "| `worker` | `app_worker` | `ks_app` e `ks_maintainer` |",
            "| `seal` | `app_seal` | `ks_app` |",
            "| `validator` | `app_validator` | não usa |",
            "| `ops` | `app_ops` | não usa |");
    assertThat(section(read(GUIDE), "### Quando um processo recusa a subida"))
        .contains("`role <papel> is a member of <outro>`", "\"Quem concedeu uma filiação\"")
        .contains("`owner role <dono> has the attribute <atributo>`", "its session belongs to")
        .contains("the rate limiter connects to the main database as")
        .contains("`owner role app_bootstrap lacks the attribute BYPASSRLS`")
        .contains("Aplicar as migrações de novo não o repõe")
        .contains("`owner role app_bootstrap does not exist`", "É a V1 que cria o papel")
        .contains("`CREATEROLE`, o próprio `BYPASSRLS` e `ADMIN` sobre o papel")
        .contains("has the attribute", "has the member", "is not a known runtime role")
        .contains("is required outside the local mode", "could not be checked");
  }

  @Test
  void theGuidesListTheNamesOfTheEnvironment() throws IOException {
    assertThat(read("docs/dev/ambiente-local.md"))
        .contains("lista fechada `local`, `test`, `integration`, `staging` e `production`")
        .contains("maiúscula ou espaço a mais também não sobe");
    assertThat(read("README.md"))
        .contains("`local`, `test`, `integration`, `staging` ou `production`, exatamente assim");
  }

  /** A seção se acha pela mensagem do Flyway e traz os três comandos na ordem. */
  @Test
  void localGuideTellsHowToRecreateTheDatabaseAfterTheChecksumMismatch() throws IOException {
    String guide = read("docs/dev/ambiente-local.md");

    assertThat(section(guide, "### Checksum mismatch: recriar o banco local"))
        .contains("Migration checksum mismatch for migration version 1")
        .containsSubsequence(
            RECREATE,
            "rm -rf .okei-local/worm",
            "docker compose --env-file .okei-local/ports.env up -d --wait")
        .contains("não mudam", "Testcontainers", "só para essas cinco migrações")
        .contains("`MigrationChecksumTest`");
    assertThat(guide).contains(GUIDE);
  }

  @Test
  void readmeAndTheIsolationGuideCiteTheGuideAndTheRecreation() throws IOException {
    assertThat(section(read("README.md"), "## Banco de dados"))
        .contains(GUIDE, "Migration checksum mismatch", RECREATE, ".okei-local/worm")
        .contains("da V1, da V6 e da V22", "só para essas cinco migrações");
    assertThat(section(read("docs/dev/tenant-isolation.md"), "## Quem aplica a V1"))
        .contains(GUIDE, "`CREATEROLE`", "`BYPASSRLS`");
  }
}
