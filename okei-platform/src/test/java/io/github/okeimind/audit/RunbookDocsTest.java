package io.github.okeimind.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.okeimind.privacy.DestructionScopeResolver;
import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.privacy.TombstoneUnion;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * O runbook de restauração depois do expurgo: os cinco passos na ordem, nenhum nome que não exista
 * no código ou no esquema, os mesmos trechos em Java do teste que o executa, e as regras de escrita
 * do repositório.
 */
class RunbookDocsTest {

  private static final Runbook RUNBOOK = Runbook.read();
  private static final Pattern CODE = Pattern.compile("`([^`\\n]+)`");
  private static final Pattern FENCED = Pattern.compile("(?ms)^```.*?^```$");
  private static final Pattern PLACEHOLDER = Pattern.compile("__[A-Z]+__");

  /** Palavras do texto que não são nome do projeto: programas, valores e variáveis dos comandos. */
  private static final Set<String> COMMON = Set.of("postgres", "f", "0", "Decrypt");

  @Test
  void theFiveStepsCarryTheirKeyTermsInOrder() {
    Map<Integer, List<String>> steps = new LinkedHashMap<>();
    steps.put(
        1,
        List.of(
            "restaurar só o banco que precisa voltar no tempo",
            "O banco que não precisa voltar fica como está",
            "recovery_target_name",
            "pg_is_in_recovery"));
    steps.put(
        2, List.of("três fontes", "tombstone_log", "public.signer_key_tombstone", "tombstones/"));
    steps.put(
        3,
        List.of(
            "numa transação",
            "tombstone_log",
            "union.apply(",
            "SELECT count(*)",
            "A consulta só vê a chave que tem linha no `tombstone_log`",
            "quem decide é o verificador, no passo 5"));
    steps.put(
        4,
        List.of(
            "operação de destruição da aplicação",
            "lê a lápide antes de gravar",
            "o mais antigo",
            "na mesma transação",
            "com o `operator` como ator",
            "Nenhuma lápide é gravada na WORM por fora",
            "`withoutSigner`",
            "signer.key_destroyed"));
    steps.put(5, List.of("verifier.verify()", "só reabre", "quatro itens", "anchor_extra_version"));
    int previous = -1;
    for (Map.Entry<Integer, List<String>> step : steps.entrySet()) {
      int start = RUNBOOK.text().indexOf("\n## Passo " + step.getKey() + ": ");
      assertThat(start).as("passo " + step.getKey()).isGreaterThan(previous);
      previous = start;
      assertThat(RUNBOOK.step(step.getKey())).containsSubsequence(step.getValue());
    }
    assertThat(RUNBOOK.text()).doesNotContain("\n## Passo 6");
  }

  /**
   * Cada nome entre crases existe: tabela na migração, classe, método, campo de relatório, alerta,
   * tipo de evento, propriedade, perfil, papel ou arquivo. Um nome que não é de nenhuma dessas
   * formas reprova, para o texto não ganhar um nome que ninguém confere.
   */
  @Test
  void everyNameInTheTextExistsInTheCodeOrInTheSchema() {
    Set<String> names =
        CODE.matcher(FENCED.matcher(RUNBOOK.text()).replaceAll(""))
            .results()
            .map(result -> result.group(1))
            .collect(Collectors.toCollection(LinkedHashSet::new));

    assertThat(names).contains("tombstone_log", "TombstoneUnion", "signer.key_destroyed");
    assertThat(names.stream().filter(name -> !exists(name)).toList()).isEmpty();
  }

  /** Controle da conferência de nomes. */
  @Test
  void aNameThatDoesNotExistIsReported() {
    assertThat(
            List.of(
                "signer_key_tombstones",
                "TombstoneUnions",
                "withoutSigners",
                "okei.jobs.disabled",
                "destroyed_key_missing",
                "docs/dev/missing.md",
                "validators"))
        .noneMatch(RunbookDocsTest::exists);
  }

  private static boolean exists(String name) {
    return COMMON.contains(name)
        || table(name)
        || type(name)
        || member(name)
        || Arrays.stream(DestructionVerifier.Alert.values()).anyMatch(a -> a.value().equals(name))
        || AuditCatalog.type(name).isPresent()
        || Arrays.stream(ActorType.values())
            .anyMatch(actor -> actor.name().toLowerCase(Locale.ROOT).equals(name))
        || (name.startsWith("okei.") && MAIN_SOURCES.contains(name.split("=")[0]))
        || Files.exists(resource("application-" + name + ".yml"))
        || (name.startsWith("docs/") && Files.exists(Runbook.root().resolve(name)))
        || (name.startsWith("okei-platform/target/")
            && read(source("test", "audit/RunbookRestoreIT.java"))
                .contains("\"" + name.substring(name.lastIndexOf('/') + 1) + "\""))
        || (name.startsWith("tombstones/") && MAIN_SOURCES.contains("\"tombstones/\""))
        || name.equals("key_ref")
        || name.equals("reason");
  }

  private static boolean table(String name) {
    return Pattern.compile("CREATE TABLE (public\\.)?" + Pattern.quote(name) + "\\s")
        .matcher(MIGRATIONS)
        .find();
  }

  private static boolean type(String name) {
    return name.matches("[A-Z]\\w+")
        && (Files.exists(source("main", "privacy/" + name + ".java"))
            || Files.exists(source("main", "audit/" + name + ".java"))
            || Files.exists(source("test", "audit/" + name + ".java")));
  }

  /** Componente ou método dos relatórios da união e do verificador, com ou sem a variável. */
  private static boolean member(String name) {
    String method = name.replaceFirst("^verified\\.", "").replace("()", "");
    return Stream.of(TombstoneUnion.UnionReport.class, DestructionVerifier.Report.class)
        .flatMap(type -> Arrays.stream(type.getDeclaredMethods()))
        .map(Method::getName)
        .anyMatch(method::equals);
  }

  /** Os trechos em Java são os que o teste do runbook executa, salvo a quebra de linha. */
  @Test
  void theJavaSnippetsAreTheOnesTheRunbookTestExecutes() {
    String executed = squeeze(read(source("test", "audit/RunbookRestoreIT.java")));

    assertThat(RUNBOOK.java()).hasSize(2);
    assertThat(RUNBOOK.java())
        .allSatisfy(snippet -> assertThat(executed).contains(squeeze(snippet)));
    assertThat(executed)
        .as("as consultas e os comandos saem do arquivo")
        .contains(
            "runbook.shell(1)",
            "runbook.sql(1)",
            "runbook.shell(2)",
            "runbook.sql(2)",
            "runbook.sql(3)",
            "runbook.sql(4)");
    assertThat(RUNBOOK.shell(1)).hasSize(1);
    assertThat(RUNBOOK.sql(1)).hasSize(1);
    assertThat(RUNBOOK.shell(2)).hasSize(1);
    assertThat(RUNBOOK.sql(2)).hasSize(2);
    assertThat(RUNBOOK.sql(3)).hasSize(1);
    assertThat(RUNBOOK.sql(4)).hasSize(1);
  }

  /** O que o runbook não resolve está dito, com a janela e o guia que a declara. */
  @Test
  void theLimitsAreDeclared() {
    assertThat(DestructionScopeResolver.NONE.resolve(java.util.UUID.randomUUID()))
        .as("o padrão da aplicação não acha o signatário, como o texto diz")
        .isEmpty();
    assertThat(RUNBOOK.text())
        .contains("por até 60 s", "por até 8 dias", "a união não a tira de lá")
        .contains("sem rota HTTP e sem comando próprio")
        .contains("O padrão da aplicação não acha nenhum")
        .contains("- Comando para o operador: a aplicação não tem um")
        .contains("Essa configuração só sobe em modo local")
        .contains("Os passos 3 a 5 só foram executados em modo local")
        .contains("- Restauração com perda declarada: não há como registrar")
        .contains("não foram executadas")
        .contains("## Saída registrada");
    assertThat(read(Runbook.root().resolve("docs/dev/keystore.md")))
        .contains("Janela da chave destruída", "8 dias");
  }

  /** Regras de escrita do repositório público, sem identificador interno. */
  @Test
  void theTextFollowsTheWritingRules() {
    String text = RUNBOOK.text();
    assertThat(PLACEHOLDER.matcher(text).find()).as("marcador por preencher").isFalse();
    assertThat(text).doesNotContain("—", "–", "**");
    assertThat(
            Pattern.compile(
                    "\\b(FR|NFR|CON|DP|CRIT|ARCH|OQ|ADR|RR|SEC|REQ|OKEI)-?\\d|\\bR3\\d\\d-|\\bstor(y|ies)\\b",
                    Pattern.CASE_INSENSITIVE)
                .matcher(text)
                .results()
                .map(MatchResult::group)
                .toList())
        .isEmpty();
    assertThat(
            Pattern.compile(
                    "\\b(robust|crucia|essencia|poderos|abrangent|garant|elev)\\w*",
                    Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                .matcher(text)
                .results()
                .map(MatchResult::group)
                .toList())
        .isEmpty();
  }

  /**
   * A lista de termos proibidos fica fora do repositório. Com a variável do hook, o arquivo é
   * varrido aqui também, sem mostrar o termo; sem ela, quem varre são o hook e o CI.
   */
  @Test
  void noForbiddenTermIsInTheText() throws IOException {
    String list = System.getenv("OKEI_FORBIDDEN_TERMS_FILE");
    assumeTrue(list != null, "OKEI_FORBIDDEN_TERMS_FILE is not set");
    String text = RUNBOOK.text().toLowerCase(Locale.ROOT);
    List<String> terms =
        Files.readAllLines(Path.of(list)).stream()
            .map(String::strip)
            .filter(term -> !term.isEmpty() && !term.startsWith("#"))
            .map(term -> term.toLowerCase(Locale.ROOT))
            .toList();

    assertThat(terms.isEmpty()).as("lista vazia").isFalse();
    assertThat(terms.stream().filter(text::contains).count()).as("ocorrências").isZero();
  }

  private static final String MIGRATIONS = tree(resource("db"), ".sql");
  private static final String MAIN_SOURCES =
      tree(source("main", ""), ".java") + tree(resource(""), ".yml");

  private static Path module() {
    return Runbook.root().resolve("okei-platform");
  }

  private static Path resource(String path) {
    return module().resolve("src/main/resources").resolve(path);
  }

  private static Path source(String set, String path) {
    return module().resolve("src").resolve(set).resolve("java/io/github/okeimind").resolve(path);
  }

  private static String tree(Path directory, String suffix) {
    try (Stream<Path> files = Files.walk(directory)) {
      return files
          .filter(file -> file.toString().endsWith(suffix))
          .sorted()
          .map(RunbookDocsTest::read)
          .collect(Collectors.joining("\n"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String read(Path file) {
    try {
      return Files.readString(file, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String squeeze(String code) {
    return code.replaceAll("\\s+", "");
  }
}
