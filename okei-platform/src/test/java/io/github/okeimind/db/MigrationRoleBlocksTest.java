package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.ExpectedRoleMemberships;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Leitura das migrações que criam papel, para que elas rodem com um administrador sem superusuário:
 * a criação tolera outro banco do mesmo cluster criando o papel ao mesmo tempo, nenhuma cláusula
 * pede superusuário, e o papel que já existe tem os atributos e a filiação conferidos. Confere
 * também a ordem entre a troca de dono de uma função e os privilégios dela. As iscas ficam em
 * {@code archfixtures/roleblocks} e {@code archfixtures/functionowner}.
 */
class MigrationRoleBlocksTest {

  /** Papéis que cada migração cria. Lista fixa: migração nova que cria papel acrescenta a linha. */
  private static final Map<String, Set<String>> ROLES_BY_FILE =
      Map.of(
          "migration/V1__baseline_roles.sql",
          Set.of(
              "app_migrator",
              "app_api",
              "app_worker",
              "app_seal",
              "app_validator",
              "app_bootstrap"),
          "migration/V6__bootstrap_and_queue_functions.sql",
          Set.of("app_queue"),
          "migration/V22__operator_and_ops_role.sql",
          Set.of("app_ops"),
          "keystore/V1__keystore.sql",
          Set.of("ks_migrator", "ks_app"),
          "keystore/V3__rewrite_role.sql",
          Set.of("ks_maintainer"));

  /** Versão a partir da qual a troca de dono é a última instrução sobre a função. */
  private static final Map<String, Integer> OWNER_LAST_FROM =
      Map.of("migration", 23, "keystore", 9);

  private static final Pattern DO_BLOCK = Pattern.compile("(?is)\\bDO\\s+\\$\\$.*?\\$\\$\\s*;");
  private static final Pattern CREATE_ROLE =
      Pattern.compile("(?i)\\bCREATE\\s+(?:ROLE|USER|GROUP)\\s+(%I|\\w+)");
  private static final Pattern HANDLER =
      Pattern.compile("(?is)\\G.*?\\bEXCEPTION\\s+WHEN\\s+(.*?)\\s+THEN\\b");
  private static final Pattern SUPERUSER_CLAUSE =
      Pattern.compile("(?i)\\b(NOSUPERUSER|NOREPLICATION)\\b");

  /** Tirar um atributo a mais esconde que alguém o deu: a migração recusa o papel. */
  private static final Pattern SILENT_REMOVAL =
      Pattern.compile("(?i)\\b(NOBYPASSRLS|NOCREATEROLE|NOCREATEDB|NOLOGIN)\\b");

  /** MEMBER aceita a filiação sem herança, que não dá o privilégio que a migração confere. */
  private static final Pattern MEMBER_WITHOUT_INHERITANCE =
      Pattern.compile("(?i)\\bpg_has_role\\s*\\([^)]*'\\s*MEMBER\\s*'\\s*\\)");

  /** Linha da tabela de papéis de um bloco: nome, login, BYPASSRLS e filiações esperadas. */
  private static final Pattern ROLE_ROW =
      Pattern.compile(
          "\\('(\\w+)',\\s*(true|false),\\s*(true|false),\\s*ARRAY\\[([^\\]]*)\\]::text\\[\\]\\)");

  // Blocos de papel

  /** O que falta a um arquivo para criar papel sem superusuário e sem corrida. */
  private static List<String> violations(String sql) {
    List<String> violations = new ArrayList<>();
    Matcher clause = SUPERUSER_CLAUSE.matcher(sql);
    while (clause.find()) {
      violations.add("clause " + clause.group(1));
    }
    String outside = DO_BLOCK.matcher(sql).replaceAll("");
    if (CREATE_ROLE.matcher(outside).find()) {
      violations.add("role created outside a block");
    }
    for (String block : blocksThatCreateRoles(sql)) {
      Matcher create = CREATE_ROLE.matcher(block);
      while (create.find()) {
        Matcher handler = HANDLER.matcher(block);
        String caught = handler.find(create.end()) ? handler.group(1) : "";
        for (String condition : List.of("duplicate_object", "unique_violation")) {
          if (!caught.contains(condition)) {
            violations.add("creation without " + condition);
          }
        }
      }
      for (String checked :
          List.of(
              "rolsuper",
              "rolreplication",
              "rolbypassrls",
              "rolcreaterole",
              "rolcreatedb",
              "rolcanlogin",
              "pg_auth_members")) {
        if (!block.contains(checked)) {
          violations.add("existing role without the check of " + checked);
        }
      }
    }
    return violations;
  }

  private static List<String> silentRemovals(String sql) {
    return SILENT_REMOVAL.matcher(sql).results().map(match -> match.group(1)).toList();
  }

  private static List<String> blocksThatCreateRoles(String sql) {
    return DO_BLOCK
        .matcher(sql)
        .results()
        .map(java.util.regex.MatchResult::group)
        .filter(block -> CREATE_ROLE.matcher(block).find())
        .toList();
  }

  /** Papéis que o arquivo cria, com a filiação que o bloco aceita de cada um. */
  private static Map<String, Set<String>> membershipsAcceptedBy(String sql) {
    Map<String, Set<String>> accepted = new TreeMap<>();
    for (String block : blocksThatCreateRoles(sql)) {
      Matcher create = CREATE_ROLE.matcher(block);
      while (create.find()) {
        assertThat(create.group(1)).as("papel criado fora da tabela do bloco").isEqualTo("%I");
        assertThat(block).contains("granted.rolname <> ALL (expected.member_of)");
        Matcher row = ROLE_ROW.matcher(block);
        while (row.find()) {
          Set<String> memberOf = new TreeSet<>();
          for (String role : row.group(4).split(",")) {
            if (!role.isBlank()) {
              memberOf.add(role.strip().replace("'", ""));
            }
          }
          accepted.put(row.group(1), memberOf);
        }
      }
    }
    return accepted;
  }

  /** Papéis que o arquivo cria, com os atributos que o bloco dá e aceita de cada um. */
  private static Map<String, Set<String>> attributesAcceptedBy(String sql) {
    Map<String, Set<String>> accepted = new TreeMap<>();
    for (String block : blocksThatCreateRoles(sql)) {
      Matcher row = ROLE_ROW.matcher(block);
      while (row.find()) {
        Set<String> attributes = new TreeSet<>();
        if (row.group(2).equals("true")) {
          attributes.add("LOGIN");
        }
        if (row.group(3).equals("true")) {
          attributes.add("BYPASSRLS");
        }
        accepted.put(row.group(1), attributes);
      }
    }
    return accepted;
  }

  @Test
  void everyMigrationCreatesRolesWithoutSuperuserAndWithoutARace() throws IOException {
    Map<String, String> migrations = MigrationFiles.statements();
    assertThat(migrations.keySet()).containsAll(ROLES_BY_FILE.keySet());

    Map<String, List<String>> violations = new LinkedHashMap<>();
    migrations.forEach((file, sql) -> {
      List<String> found = violations(sql);
      if (!found.isEmpty()) {
        violations.put(file, found);
      }
    });
    assertThat(violations).isEmpty();
  }

  @Test
  void roleBlockCheckPointsToEachBait() throws IOException {
    assertThat(violations(MigrationFiles.bait("roleblocks/create_without_unique_violation.sql")))
        .contains("creation without unique_violation");
    assertThat(violations(MigrationFiles.bait("roleblocks/alter_with_nosuperuser.sql")))
        .containsExactly("clause NOSUPERUSER");
    assertThat(violations(MigrationFiles.bait("roleblocks/membership_not_checked.sql")))
        .containsExactly("existing role without the check of pg_auth_members");
  }

  /** O bloco é o mesmo nas cinco migrações; só a tabela de papéis muda. */
  @Test
  void roleBlocksDifferOnlyInTheTable() throws IOException {
    Map<String, String> blocks = new TreeMap<>();
    MigrationFiles.statements()
        .forEach((file, sql) ->
            blocksThatCreateRoles(sql).stream()
                .forEach(block ->
                    blocks.put(file, block.replaceFirst("(?s)\\(VALUES.*?\\) AS role \\(", ""))));

    assertThat(blocks)
        .containsOnlyKeys(
            "migration/V1__baseline_roles.sql",
            "migration/V6__bootstrap_and_queue_functions.sql",
            "migration/V22__operator_and_ops_role.sql",
            "keystore/V1__keystore.sql",
            "keystore/V3__rewrite_role.sql");
    assertThat(Set.copyOf(blocks.values())).hasSize(1);
  }

  @Test
  void noMigrationRemovesAnAttributeInsteadOfRefusingTheRole() throws IOException {
    Map<String, List<String>> removals = new TreeMap<>();
    MigrationFiles.statements()
        .forEach((file, sql) -> {
          if (!silentRemovals(sql).isEmpty()) {
            removals.put(file, silentRemovals(sql));
          }
        });

    assertThat(removals).isEmpty();
    assertThat(silentRemovals(MigrationFiles.bait("roleblocks/extra_attribute_removed.sql")))
        .containsExactly("NOBYPASSRLS");
  }

  @Test
  void membershipIsCheckedByUsageAndNotByMember() throws IOException {
    assertThat(MigrationFiles.statements())
        .allSatisfy((file, sql) ->
            assertThat(MEMBER_WITHOUT_INHERITANCE.matcher(sql).find()).as(file).isFalse());
    assertThat(
            MEMBER_WITHOUT_INHERITANCE
                .matcher(MigrationFiles.bait("roleblocks/member_without_inheritance.sql"))
                .find())
        .isTrue();
  }

  @Test
  void eachMigrationCreatesOnlyTheRolesOfTheFixedList() throws IOException {
    Map<String, Set<String>> created = new TreeMap<>();
    MigrationFiles.statements()
        .forEach((file, sql) -> {
          Set<String> roles = membershipsAcceptedBy(sql).keySet();
          if (!roles.isEmpty()) {
            created.put(file, roles);
          }
        });

    assertThat(created).isEqualTo(new TreeMap<>(ROLES_BY_FILE));
  }

  /** A subida confere os papéis donos pela lista do código: os atributos são os da migração. */
  @Test
  void attributesWrittenInTheMigrationsAreTheOnesOfTheCode() throws IOException {
    Map<String, Set<String>> written = new TreeMap<>();
    for (String sql : MigrationFiles.statements().values()) {
      written.putAll(attributesAcceptedBy(sql));
    }

    assertThat(written.keySet()).isEqualTo(ExpectedRoleMemberships.all().keySet());
    assertThat(written)
        .allSatisfy((role, attributes) ->
            assertThat(ExpectedRoleMemberships.attributesOf(role)).as(role).isEqualTo(attributes));
  }

  /** A lista escrita nos blocos é a do código, e a do código é esta, fixa aqui. */
  @Test
  void membershipsWrittenInTheMigrationsAreTheOnesOfTheCode() throws IOException {
    Map<String, Set<String>> written = new TreeMap<>();
    for (String sql : MigrationFiles.statements().values()) {
      written.putAll(membershipsAcceptedBy(sql));
    }

    assertThat(written).isEqualTo(new TreeMap<>(ExpectedRoleMemberships.all()));
    assertThat(ExpectedRoleMemberships.all())
        .containsOnlyKeys(
            "app_migrator",
            "app_api",
            "app_worker",
            "app_seal",
            "app_validator",
            "app_bootstrap",
            "app_queue",
            "app_ops",
            "ks_migrator",
            "ks_app",
            "ks_maintainer")
        .allSatisfy((role, memberOf) ->
            assertThat(memberOf)
                .isEqualTo(
                    role.equals("ks_maintainer") ? Set.of("pg_checkpoint") : Set.<String>of()));
  }

  // Dono de função

  private static final Pattern OWNER_CHANGE =
      Pattern.compile(
          "(?is)\\bALTER\\s+(?:FUNCTION|PROCEDURE|ROUTINE)\\s+([\\w.\"]+)[^;]*?"
              + "\\bOWNER\\s+TO\\b");
  private static final Pattern FUNCTION_PRIVILEGE =
      Pattern.compile(
          "(?is)\\b(GRANT|REVOKE)\\b[^;]*?\\bON\\s+(?:FUNCTION|PROCEDURE|ROUTINE)\\s+"
              + "([^;]*?)\\s+(?:TO|FROM)\\b");

  /**
   * Privilégios dados ou tirados de uma função depois da troca de dono dela. Compara pelo nome, sem
   * os argumentos: numa função com sobrecarga, a troca de dono fica depois dos privilégios de
   * todas.
   */
  private static List<String> privilegesAfterTheOwnerChange(String sql) {
    Map<String, Integer> ownerChanges = new TreeMap<>();
    Matcher change = OWNER_CHANGE.matcher(sql);
    while (change.find()) {
      ownerChanges.putIfAbsent(simpleName(change.group(1)), change.start());
    }
    List<String> late = new ArrayList<>();
    Matcher privilege = FUNCTION_PRIVILEGE.matcher(sql);
    while (privilege.find()) {
      for (String function : privilege.group(2).replaceAll("\\([^)]*\\)", "").split(",")) {
        Integer changed = ownerChanges.get(simpleName(function));
        if (changed != null && privilege.start() > changed) {
          late.add(privilege.group(1) + " " + simpleName(function));
        }
      }
    }
    return late;
  }

  private static String simpleName(String function) {
    String name = function.strip().replace("\"", "");
    return name.substring(name.lastIndexOf('.') + 1);
  }

  /**
   * Nas migrações antigas o REVOKE e o GRANT vêm depois do OWNER TO, e por isso o administrador
   * herda os donos de função. As novas não dependem disso.
   */
  @Test
  void ownerChangeIsTheLastStatementAboutAFunctionInNewMigrations() throws IOException {
    Map<String, List<String>> late = new LinkedHashMap<>();
    List<String> checked = new ArrayList<>();
    MigrationFiles.statements()
        .forEach((file, sql) -> {
          if (MigrationFiles.version(file)
              < OWNER_LAST_FROM.get(file.substring(0, file.indexOf('/')))) {
            return;
          }
          checked.add(file);
          List<String> found = privilegesAfterTheOwnerChange(sql);
          if (!found.isEmpty()) {
            late.put(file, found);
          }
        });

    assertThat(late).isEmpty();
    assertThat(checked).contains("keystore/V9__wal_cycle_grants_check.sql");
  }

  @Test
  void ownerChangeCheckPointsToTheBaitAndAcceptsTheRightOrder() throws IOException {
    assertThat(
            privilegesAfterTheOwnerChange(
                MigrationFiles.bait("functionowner/grant_after_owner.sql")))
        .containsExactly("REVOKE bait_function", "GRANT bait_function");
    assertThat(
            privilegesAfterTheOwnerChange(
                MigrationFiles.bait("functionowner/grant_before_owner.sql")))
        .isEmpty();
    // Uma migração antiga de verdade, na ordem trocada: a leitura a enxerga.
    assertThat(
            privilegesAfterTheOwnerChange(
                MigrationFiles.statements().get("migration/V16__list_destroyed_key_events.sql")))
        .containsExactly("REVOKE list_destroyed_key_events", "GRANT list_destroyed_key_events");
  }
}
