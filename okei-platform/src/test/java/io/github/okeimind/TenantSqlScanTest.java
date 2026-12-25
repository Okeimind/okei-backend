package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BinaryOperator;
import java.util.regex.Matcher;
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
 * <p>Duas exceções do contexto: a classe da trava do agendador põe a transação dela em UTC, e a da
 * conferência dos gatilhos fixa os ajustes que mudam o texto do catálogo. Cada uma só com o texto
 * exato de {@link #PERMITTED} na própria chamada que o executa, uma vez. Outro valor, outra classe,
 * uma repetição, outro comando na mesma string ou o texto alterado antes de executar continuam
 * reprovando.
 *
 * <p>Localização da credencial de API: só o módulo {@code iam} chama a função {@code
 * resolve_credential}.
 *
 * <p>Trava consultiva: só a de transação que não espera ({@code pg_try_advisory_xact_lock}). A de
 * sessão fica presa na conexão devolvida ao pool, a que espera prende a conexão da requisição, e a
 * compartilhada não exclui a outra requisição.
 *
 * <p>Conferência dos gatilhos do banco principal: o SQL dela só cita tabela de {@code pg_catalog}.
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

  private static final List<String> LOCK_TIME_ZONE = List.of("SET LOCAL TIME ZONE 'UTC'");

  private static final List<String> CATALOG_SETTINGS =
      List.of(
          "SET LOCAL search_path = pg_catalog, pg_temp", "SET LOCAL quote_all_identifiers = off");

  /** Os comandos permitidos em cada fonte e na classe que guarda o texto depois de compilada. */
  private static final Map<String, List<String>> PERMITTED =
      Map.of(
          "ops/internal/jobs/SchedulerLocks.java", LOCK_TIME_ZONE,
          "ops/internal/jobs/SchedulerLocks$UtcTransactions.class", LOCK_TIME_ZONE,
          "ops/internal/guard/MainTriggerGuard.java", CATALOG_SETTINGS,
          "ops/internal/guard/MainTriggerGuard.class", CATALOG_SETTINGS);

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

  /** Tabela lida ou gravada sem ser do catálogo, na conferência dos gatilhos. */
  private static final Map<String, Pattern> TABLE_OUTSIDE_THE_CATALOG =
      Map.of(
          "table outside pg_catalog",
          Pattern.compile("\\b(?:FROM|JOIN|INTO|UPDATE|TABLE) (?!pg_catalog\\.)[a-z\"]"));

  private static final Map<String, Pattern> CATALOG_TABLE =
      Map.of("pg_trigger", Pattern.compile("\\bFROM pg_catalog\\.pg_trigger\\b"));

  private static final Pattern UNICODE_ESCAPE = Pattern.compile("\\\\(?:\\\\|u+([0-9a-fA-F]{4}))");
  private static final Pattern OCTAL_ESCAPE =
      Pattern.compile("\\\\(?:\\\\|([0-3][0-7]{2}|[0-7]{1,2}))");

  private static final String BETWEEN_LITERALS = "(?:[\\s()]++|//[^\\n]*+|/\\*(?s:.*?)\\*/)*+";
  private static final Pattern JOINED_LITERALS =
      Pattern.compile(
          "(?:\"\"\"|\")"
              + BETWEEN_LITERALS
              + "\\+"
              + BETWEEN_LITERALS
              + "(?:\"\"\"[ \\t]*\\n\\s*|\")");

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

    assertThat(scanContext(sources, ".java")).isEmpty();
    assertThat(scanContext(classes, ".class")).isEmpty();
    // Sem as exceções aparecem só as duas classes: elas não escondem outro uso e são necessárias.
    assertThat(scan(sources, ".java", CONTEXT_SQL, "tenancy"))
        .containsExactlyInAnyOrder(
            "ops/internal/jobs/SchedulerLocks.java: SET LOCAL",
            "ops/internal/guard/MainTriggerGuard.java: SET LOCAL");
    assertThat(scan(classes, ".class", CONTEXT_SQL, "tenancy"))
        .containsExactlyInAnyOrder(
            "ops/internal/jobs/SchedulerLocks$UtcTransactions.class: SET LOCAL",
            "ops/internal/guard/MainTriggerGuard.class: SET LOCAL");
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

      List<String> findings = scanContext(root, extension);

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

  @Test
  void onlyTheExactTimeZoneOfTheSchedulerLockIsPermitted() throws IOException {
    String lock = "ops/internal/jobs/SchedulerLocks";
    String compiled = lock + "$UtcTransactions.class: SET LOCAL";
    String source = lock + ".java: SET LOCAL";

    assertThat(lockBait("permitted", ".java")).isEmpty();
    assertThat(lockBait("permitted", ".class")).isEmpty();

    assertThat(lockBait("othervalue", ".java")).containsExactly(source);
    assertThat(lockBait("othervalue", ".class")).containsExactly(compiled);

    assertThat(lockBait("otherclass", ".java"))
        .containsExactlyInAnyOrder(
            "ops/internal/jobs/OtherLocks.java: SET LOCAL",
            "sealing/SchedulerLocks.java: SET LOCAL");
    assertThat(lockBait("otherclass", ".class"))
        .containsExactlyInAnyOrder(
            "ops/internal/jobs/OtherLocks$UtcTransactions.class: SET LOCAL",
            "sealing/SchedulerLocks$UtcTransactions.class: SET LOCAL");
    assertThat(lockBait("othernested", ".class"))
        .containsExactly(lock + "$OtherTransactions.class: SET LOCAL");

    assertThat(lockBait("followed", ".java")).containsExactly(source);
    assertThat(lockBait("followed", ".class")).containsExactly(compiled);
    assertThat(lockBait("concatenated", ".java")).containsExactly(source);
    assertThat(lockBait("concatenated", ".class")).containsExactly(compiled);

    assertThat(lockBait("followedbyreset", ".java")).containsExactly(source);
    assertThat(lockBait("followedbyreset", ".class")).containsExactly(compiled);

    assertThat(lockBait("repeated", ".java")).containsExactly(source);

    // O texto alterado em execução não aparece na classe compilada: só o fonte o acusa.
    for (String altered :
        List.of(
            "replaced", "variable", "readbyanother", "split", "escaped", "splitreadbyanother")) {
      assertThat(lockBait(altered, ".java")).as(altered).containsExactly(source);
    }
  }

  private static List<String> lockBait(String name, String extension) throws IOException {
    return bait("locktimezone/" + name, extension);
  }

  private static List<String> bait(String name, String extension) throws IOException {
    String base = extension.equals(".java") ? "src/test/java" : "target/test-classes";
    return scanContext(module.resolve(base + "/archfixtures/" + name), extension);
  }

  @Test
  void onlyTheExactSettingsOfTheTriggerGuardArePermitted() throws IOException {
    for (String extension : List.of(".java", ".class")) {
      assertThat(bait("catalogsettings/permitted", extension)).isEmpty();
      assertThat(bait("catalogsettings/othervalue", extension))
          .containsExactly("ops/internal/guard/MainTriggerGuard" + extension + ": SET LOCAL");
      assertThat(bait("catalogsettings/otherclass", extension))
          .containsExactly("ops/internal/guard/OtherGuard" + extension + ": SET LOCAL");
    }
    // O compilador junta os pedaços e traduz o escape: na classe sobra o texto permitido.
    for (String altered : List.of("split", "escaped", "splitreadbyanother")) {
      assertThat(bait("catalogsettings/" + altered, ".java"))
          .as(altered)
          .containsExactly("ops/internal/guard/MainTriggerGuard.java: SET LOCAL");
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

  // Conferência dos gatilhos

  @Test
  void theTriggerGuardReadsNoTableOutsideTheCatalog() throws IOException {
    Path guard = module.resolve("target/classes/io/github/okeimind/ops/internal/guard");

    assertThat(scan(guard, ".class", TABLE_OUTSIDE_THE_CATALOG, null)).isEmpty();
    // A varredura enxerga o SQL dela.
    assertThat(scan(guard, ".class", CATALOG_TABLE, null))
        .containsExactly("MainTriggerGuard.class: pg_trigger");
  }

  @Test
  void aTriggerGuardWithATableOfTheApplicationIsFoundInTheBaits() throws IOException {
    assertThat(
            scan(
                module.resolve("target/test-classes/archfixtures/triggerguard"),
                ".class",
                TABLE_OUTSIDE_THE_CATALOG,
                null))
        .containsExactly("ops/internal/guard/TableReadingGuard.class: table outside pg_catalog");
  }

  // Apoio

  /**
   * Arquivos com a extensão sob a raiz, salvo os do subdiretório {@code exempt}, e o nome de cada
   * padrão encontrado neles, como {@code caminho/relativo: padrão}.
   */
  private static List<String> scan(
      Path root, String extension, Map<String, Pattern> patterns, String exempt)
      throws IOException {
    return scan(root, extension, patterns, exempt, (file, text) -> text);
  }

  /** Varredura do contexto de tenant, com a exceção da trava do agendador. */
  private static List<String> scanContext(Path root, String extension) throws IOException {
    return scan(root, extension, CONTEXT_SQL, "tenancy", TenantSqlScanTest::withoutThePermitted);
  }

  /**
   * O texto do arquivo sem o primeiro uso de cada comando permitido nele; o que sobrar passa pela
   * varredura. No fonte vale só a chamada inteira, porque a string solta pode virar outro comando
   * antes de executar. Na classe vale a constante com o tamanho dela, que muda se o compilador
   * juntar outro trecho.
   */
  private static String withoutThePermitted(String file, String text) {
    String rest = text;
    for (String command : PERMITTED.getOrDefault(file, List.of())) {
      String literal =
          file.endsWith(".java")
              ? " statement.execute(\"" + command + "\");"
              : "\1\0" + (char) command.length() + command;
      int found = rest.indexOf(literal);
      if (found >= 0) {
        rest = rest.substring(0, found) + ' ' + rest.substring(found + literal.length());
      }
    }
    return file.endsWith(".java") ? asCompiled(rest) : rest;
  }

  /**
   * O fonte com as strings como o compilador as guarda: os pedaços somados viram um só, com quebra
   * de linha, parêntese ou comentário entre eles, e os escapes viram o caractere. Sem isso, o texto
   * partido some do fonte e aparece na classe como o permitido.
   */
  private static String asCompiled(String source) {
    String joined = JOINED_LITERALS.matcher(translated(UNICODE_ESCAPE, 16, source)).replaceAll("");
    return translated(OCTAL_ESCAPE, 8, joined).replace("\\s", " ");
  }

  /** A barra dupla é consumida junto, porque a segunda barra não começa um escape. */
  private static String translated(Pattern escape, int radix, String text) {
    return escape
        .matcher(text)
        .replaceAll(found ->
            Matcher.quoteReplacement(
                found.group(1) == null
                    ? found.group()
                    : String.valueOf((char) Integer.parseInt(found.group(1), radix))));
  }

  private static List<String> scan(
      Path root,
      String extension,
      Map<String, Pattern> patterns,
      String exempt,
      BinaryOperator<String> permitted)
      throws IOException {
    assertThat(root).as("diretório da varredura").isDirectory();
    List<String> findings = new ArrayList<>();
    try (Stream<Path> files = Files.walk(root)) {
      for (Path file : files.filter(path -> path.toString().endsWith(extension)).toList()) {
        Path relative = root.relativize(file);
        if (exempt != null && relative.startsWith(exempt)) {
          continue;
        }
        String path = relative.toString().replace('\\', '/');
        String text = permitted.apply(path, read(file, extension));
        patterns.forEach((name, pattern) -> {
          if (pattern.matcher(text).find()) {
            findings.add(path + ": " + name);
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
