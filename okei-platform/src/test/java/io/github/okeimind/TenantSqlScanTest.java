package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Varreduras de texto sobre o código de produção do okei-platform, nas fontes e nas classes
 * compiladas, com iscas em {@code archfixtures}.
 *
 * <p>Contexto de tenant: só o pacote {@code tenancy} chama a função de abertura ou grava variável
 * de configuração do PostgreSQL, por {@code set_config}, por {@code SET} ou {@code RESET} de
 * variável {@code app.*} em qualquer forma ou pela visão {@code pg_settings}. Cursor que sobrevive
 * ao commit: nenhuma classe, fonte ou recurso SQL abre cursor com essa opção, e nenhuma fonte usa a
 * constante de holdability do JDBC, que o compilador copia como número e a regra do {@code
 * ArchitectureTest} não enxerga.
 *
 * <p>Localização da credencial de API: só o módulo {@code iam} chama a função {@code
 * resolve_credential}.
 *
 * <p>Trava consultiva: só a de transação que não espera ({@code pg_try_advisory_xact_lock}). A de
 * sessão fica presa na conexão devolvida ao pool, a que espera prende a conexão da requisição, e a
 * compartilhada não exclui a outra requisição.
 *
 * <p>As classes são lidas como bytes: as strings ficam no pool de constantes em UTF-8, e um texto
 * em várias linhas continua com os espaços entre as palavras.
 */
class TenantSqlScanTest {

  private static final Map<String, Pattern> CONTEXT_SQL =
      Map.of(
          "open_tenant_context", Pattern.compile("(?i)open_tenant_context"),
          "set_config(", Pattern.compile("(?i)\\bset_config\\s*\\("),
          "SET LOCAL", Pattern.compile("(?i)\\bset\\s+local\\b"),
          "SET SESSION", Pattern.compile("(?i)\\bset\\s+session\\b"),
          "SET app.", Pattern.compile("(?i)\\b(re)?set\\s+(session\\s+|local\\s+)?app\\."),
          "pg_settings", Pattern.compile("(?i)\\bpg_settings\\b"));

  private static final Map<String, Pattern> CREDENTIAL_LOOKUP =
      Map.of("resolve_credential", Pattern.compile("(?i)\\bresolve_credential\\b"));

  private static final Map<String, Pattern> HOLD_SQL =
      Map.of("WITH HOLD", Pattern.compile("(?i)\\bwith\\s+hold\\b"));

  private static final Map<String, Pattern> HOLD_SOURCE =
      Map.of(
          "WITH HOLD", HOLD_SQL.get("WITH HOLD"),
          "HOLD_CURSORS_OVER_COMMIT", Pattern.compile("HOLD_CURSORS_OVER_COMMIT"));

  private static final Map<String, Pattern> ADVISORY_LOCKS =
      Map.of(
          "session advisory lock", Pattern.compile("(?i)\\bpg_(try_)?advisory_lock"),
          "advisory unlock", Pattern.compile("(?i)\\bpg_advisory_unlock"),
          "waiting advisory lock", Pattern.compile("(?i)\\bpg_advisory_xact_lock"),
          "shared advisory lock", Pattern.compile("(?i)advisory_xact_lock_shared"));

  private static final Map<String, Pattern> TRY_TRANSACTION_LOCK =
      Map.of("pg_try_advisory_xact_lock", Pattern.compile("(?i)\\bpg_try_advisory_xact_lock\\b"));

  private static Path module;

  @BeforeAll
  static void locateModule() {
    module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
  }

  // Contexto de tenant

  @Test
  void productionCodeTalksToTheTenantContextOnlyInsideTenancy() throws IOException {
    Path sources = module.resolve("src/main/java/io/github/okeimind");
    Path classes = module.resolve("target/classes/io/github/okeimind");

    assertThat(scan(sources, ".java", CONTEXT_SQL, "tenancy")).isEmpty();
    assertThat(scan(classes, ".class", CONTEXT_SQL, "tenancy")).isEmpty();
    // A varredura enxerga o tenancy, que precisa da função.
    assertThat(scan(sources.resolve("tenancy"), ".java", CONTEXT_SQL, null))
        .anyMatch(finding -> finding.contains("open_tenant_context"));
  }

  @Test
  void contextSqlOutsideTenancyIsFoundInTheBaits() throws IOException {
    for (String extension : List.of(".java", ".class")) {
      Path root =
          extension.equals(".java")
              ? module.resolve("src/test/java/archfixtures/contextsql")
              : module.resolve("target/test-classes/archfixtures/contextsql");

      List<String> findings = scan(root, extension, CONTEXT_SQL, "tenancy");

      assertThat(findings)
          .as(extension)
          .containsExactlyInAnyOrder(
              "envelopes/OpenFunctionCaller" + extension + ": open_tenant_context",
              "envelopes/SetConfigCaller" + extension + ": set_config(",
              "envelopes/SetLocalCaller" + extension + ": SET LOCAL",
              "envelopes/SetLocalCaller" + extension + ": SET app.",
              "envelopes/SetSessionCaller" + extension + ": SET SESSION",
              "envelopes/SetSessionCaller" + extension + ": SET app.",
              "envelopes/PlainSetCaller" + extension + ": SET app.",
              "envelopes/ResetCaller" + extension + ": SET app.",
              "envelopes/RoleSettingCaller" + extension + ": SET app.",
              "envelopes/PgSettingsCaller" + extension + ": pg_settings");
    }
  }

  // Localização da credencial de API

  @Test
  void productionCodeCallsTheCredentialLookupOnlyInsideIam() throws IOException {
    Path sources = module.resolve("src/main/java/io/github/okeimind");
    Path classes = module.resolve("target/classes/io/github/okeimind");

    assertThat(scan(sources, ".java", CREDENTIAL_LOOKUP, "iam")).isEmpty();
    assertThat(scan(classes, ".class", CREDENTIAL_LOOKUP, "iam")).isEmpty();
    // A varredura enxerga o iam, que chama a função.
    assertThat(scan(classes.resolve("iam"), ".class", CREDENTIAL_LOOKUP, null))
        .containsExactly("internal/CredentialResolver.class: resolve_credential");
  }

  @Test
  void credentialLookupOutsideIamIsFoundInTheBaits() throws IOException {
    for (String extension : List.of(".java", ".class")) {
      Path root =
          extension.equals(".java")
              ? module.resolve("src/test/java/archfixtures/credentiallookup")
              : module.resolve("target/test-classes/archfixtures/credentiallookup");

      assertThat(scan(root, extension, CREDENTIAL_LOOKUP, "iam"))
          .as(extension)
          .containsExactly("envelopes/CredentialPeek" + extension + ": resolve_credential");
    }
  }

  // Cursor que sobrevive ao commit

  @Test
  void productionCodeOpensNoCursorThatSurvivesTheCommit() throws IOException {
    assertThat(scan(module.resolve("target/classes"), ".class", HOLD_SQL, null)).isEmpty();
    assertThat(scan(module.resolve("src/main/resources"), ".sql", HOLD_SQL, null)).isEmpty();
    assertThat(scan(module.resolve("src/main/java"), ".java", HOLD_SOURCE, null)).isEmpty();
    // As migrações estão no alcance da varredura de recursos.
    assertThat(sqlResources(module.resolve("src/main/resources"))).isNotEmpty();
  }

  @Test
  void cursorThatSurvivesTheCommitIsFoundInTheBaits() throws IOException {
    assertThat(
            scan(
                module.resolve("target/test-classes/archfixtures/withhold"),
                ".class",
                HOLD_SQL,
                null))
        .containsExactly("envelopes/HoldCursorQueries.class: WITH HOLD");
    assertThat(
            scan(
                module.resolve("src/test/resources/archfixtures/withhold"), ".sql", HOLD_SQL, null))
        .containsExactly("declare_with_hold.sql: WITH HOLD");
    assertThat(
            scan(module.resolve("src/test/java/archfixtures/withhold"), ".java", HOLD_SOURCE, null))
        .containsExactlyInAnyOrder(
            "envelopes/HoldCursorQueries.java: WITH HOLD",
            "envelopes/HoldabilityConstant.java: HOLD_CURSORS_OVER_COMMIT");
  }

  // Trava consultiva

  @Test
  void productionCodeUsesOnlyTheTransactionLockThatDoesNotWait() throws IOException {
    assertThat(scan(module.resolve("src/main/java"), ".java", ADVISORY_LOCKS, null)).isEmpty();
    assertThat(scan(module.resolve("target/classes"), ".class", ADVISORY_LOCKS, null)).isEmpty();
    assertThat(scan(module.resolve("src/main/resources"), ".sql", ADVISORY_LOCKS, null)).isEmpty();
    // A varredura enxerga a trava permitida, no repositório do registro de idempotência.
    assertThat(
            scan(
                module.resolve("target/classes/io/github/okeimind/idempotency"),
                ".class",
                TRY_TRANSACTION_LOCK,
                null))
        .containsExactly("internal/IdempotencyRecordRepository.class: pg_try_advisory_xact_lock");
  }

  @Test
  void otherAdvisoryLocksAreFoundInTheBaits() throws IOException {
    for (String extension : List.of(".java", ".class")) {
      Path root =
          extension.equals(".java")
              ? module.resolve("src/test/java/archfixtures/advisorylock")
              : module.resolve("target/test-classes/archfixtures/advisorylock");

      assertThat(scan(root, extension, ADVISORY_LOCKS, null))
          .as(extension)
          .containsExactlyInAnyOrder(
              "idempotency/SessionLockQueries" + extension + ": session advisory lock",
              "idempotency/SessionLockQueries" + extension + ": advisory unlock",
              "idempotency/WaitingLockQueries" + extension + ": waiting advisory lock",
              "idempotency/WaitingLockQueries" + extension + ": shared advisory lock");
    }
    assertThat(
            scan(
                module.resolve("src/test/resources/archfixtures/advisorylock"),
                ".sql",
                ADVISORY_LOCKS,
                null))
        .containsExactly("session_lock.sql: session advisory lock");
  }

  // Apoio

  /**
   * Arquivos com a extensão sob a raiz, salvo os do subdiretório {@code exempt}, e o nome de cada
   * padrão encontrado neles, como {@code caminho/relativo: padrão}.
   */
  private static List<String> scan(
      Path root, String extension, Map<String, Pattern> patterns, String exempt)
      throws IOException {
    assertThat(root).as("diretório da varredura").isDirectory();
    List<String> findings = new ArrayList<>();
    try (Stream<Path> files = Files.walk(root)) {
      for (Path file : files.filter(path -> path.toString().endsWith(extension)).toList()) {
        Path relative = root.relativize(file);
        if (exempt != null && relative.startsWith(exempt)) {
          continue;
        }
        String text = read(file, extension);
        patterns.forEach((name, pattern) -> {
          if (pattern.matcher(text).find()) {
            findings.add(relative.toString().replace('\\', '/') + ": " + name);
          }
        });
      }
    }
    return findings;
  }

  private static String read(Path file, String extension) throws IOException {
    byte[] bytes = Files.readAllBytes(file);
    // Bytes da classe como Latin-1: cada byte vira um caractere, e o texto ASCII das strings
    // continua legível.
    return new String(
        bytes, extension.equals(".class") ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
  }

  private static List<Path> sqlResources(Path root) throws IOException {
    try (Stream<Path> files = Files.walk(root)) {
      return files.filter(path -> path.toString().endsWith(".sql")).toList();
    }
  }
}
