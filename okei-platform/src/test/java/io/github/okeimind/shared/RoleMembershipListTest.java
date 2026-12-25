package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * A lista de papéis do código, contra uma cópia fixa neste teste, e a regra de uma lista só: a
 * conferência da subida lê {@link ExpectedRoleMemberships}, e nenhuma outra classe de produção cita
 * os papéis do banco além das listadas aqui.
 */
class RoleMembershipListTest {

  private static final Pattern ROLE_NAME =
      Pattern.compile(
          "\\b(app_migrator|app_api|app_worker|app_seal|app_validator|app_bootstrap|app_queue"
              + "|app_ops|ks_migrator|ks_app|ks_maintainer)\\b");

  private static final Pattern COMMENT = Pattern.compile("(?s:/\\*.*?\\*/)|(?m:^\\s*//.*$)");

  /**
   * Quem mais cita papel, e quais: a conferência dos privilégios da partição do keystore, a dos
   * gatilhos, que procura quem migra e confere o dono das funções, e a ferramenta de operação, que
   * só conecta com o papel dela. Nenhuma diz filiação.
   */
  private static final Map<String, Set<String>> OTHER_CLASSES_WITH_ROLES =
      Map.of(
          "KeystorePartitionVerifier.java",
          Set.of("ks_app", "ks_maintainer", "ks_migrator"),
          "MainTriggerGuard.java",
          Set.of("app_migrator"),
          "MainTriggers.java",
          Set.of("app_migrator"),
          "OpsDatabaseRole.java",
          Set.of("app_ops"));

  private static Path basedir() {
    return Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
  }

  /** Papéis citados no código de cada arquivo, fora dos comentários. */
  private static Map<String, Set<String>> rolesByFile(Path root) throws IOException {
    Map<String, Set<String>> found = new TreeMap<>();
    try (Stream<Path> files = Files.walk(root)) {
      for (Path file : files.filter(path -> path.toString().contains(".java")).toList()) {
        String code =
            COMMENT.matcher(Files.readString(file, StandardCharsets.UTF_8)).replaceAll("");
        Set<String> roles =
            new TreeSet<>(ROLE_NAME.matcher(code).results().map(MatchResult::group).toList());
        if (!roles.isEmpty()) {
          found.put(file.getFileName().toString(), roles);
        }
      }
    }
    return found;
  }

  @Test
  void membershipsAreTheFixedOnes() {
    assertThat(ExpectedRoleMemberships.all())
        .containsExactlyInAnyOrderEntriesOf(
            Map.ofEntries(
                Map.entry("app_migrator", Set.of()),
                Map.entry("app_api", Set.of()),
                Map.entry("app_worker", Set.of()),
                Map.entry("app_seal", Set.of()),
                Map.entry("app_validator", Set.of()),
                Map.entry("app_bootstrap", Set.of()),
                Map.entry("app_queue", Set.of()),
                Map.entry("app_ops", Set.of()),
                Map.entry("ks_migrator", Set.of()),
                Map.entry("ks_app", Set.of()),
                Map.entry("ks_maintainer", Set.of("pg_checkpoint"))));
  }

  @Test
  void onlyTheBootstrapOwnerHasAnAttributeThatWidensPowerAndTwoOwnersDoNotConnect() {
    for (String role :
        List.of(
            "app_migrator",
            "app_api",
            "app_worker",
            "app_seal",
            "app_validator",
            "app_ops",
            "ks_migrator",
            "ks_app",
            "ks_maintainer")) {
      assertThat(ExpectedRoleMemberships.attributesOf(role)).as(role).containsExactly("LOGIN");
    }
    assertThat(ExpectedRoleMemberships.attributesOf("app_queue")).isEmpty();
    assertThat(ExpectedRoleMemberships.attributesOf("app_bootstrap")).containsExactly("BYPASSRLS");
  }

  @Test
  void runtimeAndOwnerRolesOfEachDatabaseAreTheFixedOnes() {
    assertThat(ExpectedRoleMemberships.runtimeRoles(RoleDatabase.MAIN))
        .containsExactlyInAnyOrder("app_api", "app_worker", "app_seal", "app_validator", "app_ops");
    assertThat(ExpectedRoleMemberships.runtimeRoles(RoleDatabase.KEYSTORE))
        .containsExactlyInAnyOrder("ks_app", "ks_maintainer");
    assertThat(ExpectedRoleMemberships.ownerRoles(RoleDatabase.MAIN))
        .containsExactlyInAnyOrder("app_migrator", "app_bootstrap", "app_queue");
    assertThat(ExpectedRoleMemberships.ownerRoles(RoleDatabase.KEYSTORE))
        .containsExactly("ks_migrator");
  }

  @Test
  void roleOutsideTheListHasNoExpectation() {
    assertThatThrownBy(() -> ExpectedRoleMemberships.of("okei_admin"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ExpectedRoleMemberships.attributesOf("okei_admin"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // Uma lista só

  @Test
  void startupCheckReadsTheListOfTheCode() {
    assertThat(
            new ClassFileImporter()
                .importClasses(DatabaseRoleStartupCheck.class).stream()
                    .flatMap(type -> type.getMethodCallsFromSelf().stream())
                    .filter(
                        call -> call.getTargetOwner().isEquivalentTo(ExpectedRoleMemberships.class))
                    .map(call -> call.getTarget().getName())
                    .distinct())
        .contains("of", "attributesOf", "runtimeRoles", "ownerRoles");
  }

  @Test
  void noOtherProductionClassHasAListOfRoles() throws IOException {
    Map<String, Set<String>> found = rolesByFile(basedir().resolve("src/main/java"));

    assertThat(found.remove("ExpectedRoleMemberships.java")).hasSize(11);
    assertThat(found).isEqualTo(OTHER_CLASSES_WITH_ROLES);
  }

  /** Isca: uma segunda lista no código da subida aparece na varredura; o comentário, não. */
  @Test
  void secondListInTheStartupCodeIsFound() throws IOException {
    assertThat(rolesByFile(basedir().resolve("src/test/resources/archfixtures/rolelist")))
        .isEqualTo(Map.of("SecondRoleList.java.txt", Set.of("app_api", "ks_maintainer")));
  }
}
