package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.CappedCommand.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** O scripts/check-it-reports.sh num repositório de mentira com dois módulos. */
class CiItReportsScriptTest {

  private static final String LISTED = "a.b.BetaIT#case1 depende do sistema operacional";

  @TempDir private Path repository;

  @BeforeEach
  void everyClassRan() throws IOException {
    source("okei-one", "AlphaIT", "class AlphaIT {}");
    source("okei-one", "StressIT", "public class StressIT {}");
    source("okei-one", "GammaTest", "class GammaTest {}");
    source("okei-two", "BetaIT", "final class BetaIT extends Base {\n  @Test void case1() {}\n}");
    Files.createDirectories(repository.resolve("okei-three/src/main/java"));
    report("okei-one", "AlphaIT", 3, 0);
    report("okei-two", "BetaIT", 2, 1);
    allowSkips(LISTED);
  }

  private void allowSkips(String... lines) throws IOException {
    Files.writeString(
        Files.createDirectories(repository.resolve("scripts")).resolve("ci-allowed-skips.txt"),
        "# lista de teste\n\n" + String.join("\n", lines));
  }

  private void source(String module, String name, String declaration) throws IOException {
    Path directory = Files.createDirectories(repository.resolve(module + "/src/test/java/a/b"));
    Files.writeString(
        directory.resolve(name + ".java"),
        "package a.b;\n\n/** Caso de " + name + ". */\n" + declaration + "\n");
  }

  private Path reportFile(String module, String name) throws IOException {
    return Files.createDirectories(repository.resolve(module + "/target/failsafe-reports"))
        .resolve("TEST-a.b." + name + ".xml");
  }

  /** Relatório com os casos case1, case2 e assim por diante; os primeiros são os pulados. */
  private void report(String module, String name, int tests, int skipped) throws IOException {
    List<String> cases = new ArrayList<>();
    for (int i = 1; i <= tests; i++) {
      cases.add(i <= skipped ? with("case" + i, "<skipped/>") : executed("case" + i));
    }
    cases(module, name, cases.toArray(String[]::new));
  }

  private void cases(String module, String name, String... cases) throws IOException {
    Files.writeString(
        reportFile(module, name),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuite version="3.0.2" name="a.b.%s" time="1.5" tests="%d" errors="0" skipped="%d" failures="0">
          <properties/>
        %s
        </testsuite>
        """
            .formatted(
                name,
                cases.length,
                Stream.of(cases).filter(each -> each.contains("<skipped")).count(),
                String.join("\n", cases)));
  }

  private static String executed(String name) {
    return "  <testcase name=\"" + name + "\" classname=\"a.b.AlphaIT\" time=\"0.2\"/>";
  }

  /** O caso com o que o Failsafe escreve dentro dele. */
  private static String with(String name, String content) {
    return executed(name).replace("/>", ">\n    " + content + "\n  </testcase>");
  }

  private Result check(String... arguments) throws Exception {
    List<String> command = new ArrayList<>();
    command.add("bash");
    command.add(HookTestRepository.scripts().resolve("check-it-reports.sh").toString());
    command.addAll(List.of(arguments));
    return CappedCommand.run(new ProcessBuilder(command).directory(repository.toFile()));
  }

  private void assertBuild(int exitCode, String... messages) throws Exception {
    Result result = check("--except", "StressIT");
    assertThat(result.exitCode()).as(result.output()).isEqualTo(exitCode);
    assertThat(result.output()).contains(messages);
  }

  @Test
  void everyClassWithAReportPasses() throws Exception {
    assertBuild(
        0,
        "okei-one: 1 classes de integração, 3 casos executados",
        "okei-two: 1 classes de integração, 1 casos executados");
  }

  @Test
  void aClassWithoutAReportIsNamed() throws Exception {
    source("okei-one", "DeltaIT", "class DeltaIT {}");

    assertBuild(1, "sem relatório: a.b.DeltaIT");
  }

  /** A contagem fecha, mas os nomes não. */
  @Test
  void oneMissingAndOneExtraDoNotCancelOut() throws Exception {
    Files.delete(reportFile("okei-one", "AlphaIT"));
    report("okei-one", "StressIT", 2, 0);

    assertBuild(1, "sem relatório: a.b.AlphaIT", "relatório a mais: a.b.StressIT");
  }

  @Test
  void aModuleWithoutAnyReportFails() throws Exception {
    Files.delete(reportFile("okei-two", "BetaIT"));
    Files.delete(repository.resolve("okei-two/target/failsafe-reports"));

    assertBuild(1, "sem relatório: a.b.BetaIT");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "abstract class BaseIT {}",
        "public abstract class BaseIT<T> {}",
        "abstract sealed class BaseIT permits AlphaIT {}",
        "interface BaseIT {}",
        "public sealed interface BaseIT permits AlphaIT {}",
        "@interface BaseIT {}"
      })
  void anAbstractClassOrAnInterfaceIsNotExpected(String declaration) throws Exception {
    source("okei-one", "BaseIT", declaration);

    assertBuild(0, "okei-one: 1 classes de integração");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "class DeltaIT extends AbstractBase {}",
        "/* abstract */ class DeltaIT {}",
        "class DeltaIT {\n  abstract static class Inner {}\n  interface DeltaITPort {}\n}",
        "@Tag(\"x\") class DeltaIT {}",
        "class DeltaIT { // sem base abstract aqui",
        "class DeltaIT { abstract static class Inner {} }",
        "public final class DeltaIT { interface Port {} }",
        "class DeltaIT /* nem interface nem abstract */ {}"
      })
  void aConcreteClassIsAlwaysExpected(String declaration) throws Exception {
    source("okei-one", "DeltaIT", declaration);

    assertBuild(1, "sem relatório: a.b.DeltaIT");
  }

  @Test
  void theReportOfANestedClassBelongsToTheOuterOne() throws Exception {
    report("okei-one", "AlphaIT$Inner", 1, 0);

    assertBuild(0, "4 casos executados");
  }

  /** Com a falha ignorada no pom, o Maven termina em sucesso e só o relatório conta. */
  @ParameterizedTest
  @CsvSource({"failsafe-reports, AlphaIT, errors", "surefire-reports, GammaTest, failures"})
  void aFailureThatMavenIgnoredFails(String directory, String name, String kind) throws Exception {
    Path report =
        Files.createDirectories(repository.resolve("okei-one/target").resolve(directory))
            .resolve("TEST-a.b." + name + ".xml");
    report("okei-one", "AlphaIT", 3, 0);
    String green = Files.readString(reportFile("okei-one", "AlphaIT"));
    Files.writeString(report, green);
    assertBuild(0, "3 casos executados");

    Files.writeString(report, green.replace(kind + "=\"0\"", kind + "=\"1\""));
    assertBuild(1, "relatórios com falha que o Maven ignorou", "TEST-a.b." + name + ".xml");
  }

  /** O outro módulo rodou, e isso não esconde o que pulou tudo. */
  @Test
  void aModuleWithEveryCaseSkippedFails() throws Exception {
    report("okei-one", "AlphaIT", 3, 3);

    assertBuild(1, "pulado fora de scripts/ci-allowed-skips.txt: a.b.AlphaIT#case3 (1)");
    assertBuild(1, "nenhum caso executado");
  }

  /** Um caso pulado já conta, mesmo com o resto da classe e do módulo executados. */
  @Test
  void aCaseSkippedOutsideTheListFails() throws Exception {
    source("okei-one", "DeltaIT", "class DeltaIT {\n  @Test void case1() {}\n}");
    report("okei-one", "DeltaIT", 14, 1);
    assertBuild(1, "pulado fora de scripts/ci-allowed-skips.txt: a.b.DeltaIT#case1 (1)");

    allowSkips(LISTED, "a.b.DeltaIT#case1 depende de um serviço");
    assertBuild(0, "pulado, com o motivo na lista: a.b.DeltaIT#case1 (1)");
  }

  /** A permissão é do caso: ela não cobre o resto da classe. */
  @Test
  void anotherSkippedCaseOfAListedClassFails() throws Exception {
    assertBuild(0, "pulado, com o motivo na lista: a.b.BetaIT#case1 (1)");

    report("okei-two", "BetaIT", 3, 2);
    assertBuild(1, "pulado fora de scripts/ci-allowed-skips.txt: a.b.BetaIT#case2 (1)");
  }

  /** A pré-condição da classe a pula inteira, e o relatório não traz os casos dela. */
  @ParameterizedTest
  @ValueSource(strings = {"initializationError", ""})
  void aClassSkippedBeforeItsCasesFails(String name) throws Exception {
    cases("okei-two", "BetaIT", with(name, "<skipped/>"));

    assertBuild(1, "pulado fora de scripts/ci-allowed-skips.txt: a.b.BetaIT#" + name + " (1)");
  }

  @Test
  void aSkippedNestedClassCountsForTheOuterOne() throws Exception {
    report("okei-one", "AlphaIT$Inner", 2, 2);

    assertBuild(1, "pulado fora de scripts/ci-allowed-skips.txt: a.b.AlphaIT#case2 (1)");
  }

  @Test
  void theRepetitionsOfACaseCountTogether() throws Exception {
    cases(
        "okei-two",
        "BetaIT",
        with("case1(int)[1]", "<skipped/>"),
        with("case1(int)[2]", "<skipped/>"),
        executed("case2"));

    assertBuild(0, "pulado, com o motivo na lista: a.b.BetaIT#case1 (2)");
  }

  /** Só o nome do método, com ou sem os parâmetros, é o caso da lista. */
  @ParameterizedTest
  @ValueSource(strings = {"case1 outro", "case1-outro", "case1Outro"})
  void aSkippedCaseWhoseNameOnlyStartsLikeAListedOneFails(String name) throws Exception {
    cases("okei-two", "BetaIT", with(name, "<skipped/>"), executed("case2"));

    assertBuild(1, "pulado fora de scripts/ci-allowed-skips.txt: a.b.BetaIT#" + name + " (1)");
  }

  /** O pulo que só está na conta do cabeçalho não tem nome para conferir na lista. */
  @Test
  void aSkipThatOnlyTheCountShowsFails() throws Exception {
    Path report = reportFile("okei-one", "AlphaIT");
    Files.writeString(report, Files.readString(report).replace("skipped=\"0\"", "skipped=\"1\""));

    assertBuild(1, "os relatórios contam 1 casos pulados e mostram 0");
  }

  @Test
  void noSkipAndAnEmptyListPass() throws Exception {
    report("okei-two", "BetaIT", 2, 0);
    allowSkips();

    assertBuild(0, "2 casos executados");
  }

  /** A linha que sobrou de um pulo antigo esconderia o próximo. */
  @Test
  void aListedCaseThatWasNotSkippedFails() throws Exception {
    report("okei-two", "BetaIT", 2, 0);

    assertBuild(1, "na lista de casos pulados, mas não foi pulado: a.b.BetaIT#case1");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", " \t ", "\r", " -", " ..."})
  void aListedCaseWithoutAReasonFails(String reason) throws Exception {
    allowSkips("a.b.BetaIT#case1" + reason);

    assertBuild(1, "caso sem motivo: a.b.BetaIT#case1");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "a.b.RenamedIT#case1",
        "BetaIT#case1",
        "a.c.BetaIT#case1",
        "a.b.BetaIT#renamed",
        "a.b.BetaIT#case",
        "a.b.BetaIT#ase1",
        "a.b.BetaIT",
        "a.b.BetaIT#",
        "a.b.BetaIT#.*",
        "a.b.*#case1",
        "a.b.Beta?T#case1",
        "../BetaIT#case1"
      })
  void aListedNameThatIsNotInTheSourcesFails(String name) throws Exception {
    allowSkips(LISTED, name + " motivo escrito");

    assertBuild(1, "caso que não existe nos fontes: " + name);
  }

  @Test
  void aCaseListedTwiceFails() throws Exception {
    allowSkips(LISTED, "a.b.BetaIT#case1 outro motivo");

    assertBuild(1, "caso repetido: a.b.BetaIT#case1");
  }

  @Test
  void aMissingListFails() throws Exception {
    Files.delete(repository.resolve("scripts/ci-allowed-skips.txt"));

    assertBuild(1, "scripts/ci-allowed-skips.txt não existe");
  }

  /** O filtro do Maven deixou a classe da lista de fora, e isso não é pulo nem linha velha. */
  @Test
  void aListedCaseThatThisJobDoesNotRunIsNotStale() throws Exception {
    Files.delete(reportFile("okei-one", "AlphaIT"));
    Files.delete(reportFile("okei-two", "BetaIT"));
    report("okei-one", "StressIT", 2, 0);

    Result result = check("--only", "StressIT");

    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(result.output()).doesNotContain("BetaIT");
  }

  private void assertCase(int exitCode, String state) throws Exception {
    Result result = check("--except", "StressIT", "--require-case", "AlphaIT#keepsApart");
    assertThat(result.exitCode()).as(result.output()).isEqualTo(exitCode);
    assertThat(result.output()).contains("caso exigido " + state + ": AlphaIT#keepsApart");
  }

  @Test
  void theRequiredCaseThatRanPasses() throws Exception {
    cases("okei-one", "AlphaIT", executed("other"), executed("keepsApart"));
    assertCase(0, "executado");

    cases(
        "okei-one",
        "AlphaIT",
        with("other", "<system-out>x</system-out>"),
        executed("keepsApart(int)[1]"));
    assertCase(0, "executado");
  }

  @ParameterizedTest
  @CsvSource({
    "<skipped/>, pulado",
    "<skipped type=\"org.opentest4j.TestAbortedException\"><![CDATA[fora do ar]]></skipped>, pulado",
    "<skipped message=\"a &gt; b\"/>, pulado",
    "<failure message=\"x\" type=\"y\"><![CDATA[z]]></failure>, com falha",
    "<error type=\"y\"/>, com falha",
    "<rerunFailure type=\"y\"/>, com falha"
  })
  void theRequiredCaseThatDidNotPassFails(String content, String state) throws Exception {
    cases("okei-one", "AlphaIT", executed("other"), with("keepsApart", content), executed("last"));
    if (state.equals("pulado")) {
      // Na lista, o pulo não reprova por ela, e só a exigência do caso pode acusar
      source("okei-one", "AlphaIT", "class AlphaIT {\n  @Test void keepsApart() {}\n}");
      allowSkips(LISTED, "a.b.AlphaIT#keepsApart um motivo");
    }

    assertCase(1, state);
  }

  /** Um caso parametrizado com uma repetição pulada não provou tudo. */
  @Test
  void oneSkippedRepetitionOfTheRequiredCaseFails() throws Exception {
    cases(
        "okei-one",
        "AlphaIT",
        executed("keepsApart(int)[1]"),
        with("keepsApart(int)[2]", "<skipped/>"));
    source("okei-one", "AlphaIT", "class AlphaIT {\n  @Test void keepsApart(int i) {}\n}");
    allowSkips(LISTED, "a.b.AlphaIT#keepsApart um motivo");

    assertCase(1, "pulado");
  }

  /** O nome tem de ser o do caso, nos relatórios da classe, e não no que um teste imprimiu. */
  @Test
  void theRequiredCaseThatIsNotInTheReportOfItsClassFails() throws Exception {
    assertCase(1, "ausente");

    cases("okei-one", "AlphaIT", executed("keepsApartRenamed"), executed("alsoKeepsApart"));
    assertCase(1, "ausente");

    cases(
        "okei-one",
        "AlphaIT",
        with("other", "<system-out><![CDATA[\n" + executed("keepsApart") + "\n]]></system-out>"));
    assertCase(1, "ausente");

    source("okei-one", "DeltaIT", "class DeltaIT {}");
    cases("okei-one", "DeltaIT", executed("keepsApart"));
    assertCase(1, "ausente");
  }

  /** Só o relatório da classe exigida conta, inclusive quando outra termina com o mesmo nome. */
  @Test
  void theRequiredCaseOfAClassThatDidNotRunFails() throws Exception {
    source("okei-one", "OtherAlphaIT", "class OtherAlphaIT {}");
    Files.delete(reportFile("okei-one", "AlphaIT"));
    cases("okei-one", "OtherAlphaIT", executed("keepsApart"));

    assertCase(1, "ausente");
  }

  @Test
  void theRequiredCaseInANestedClassPasses() throws Exception {
    cases("okei-one", "AlphaIT$Inner", executed("keepsApart"));

    assertCase(0, "executado");
  }

  @Test
  void severalClassesAreTakenTogether() throws Exception {
    source("okei-two", "DeltaIT", "class DeltaIT {}");
    report("okei-two", "DeltaIT", 2, 0);
    Files.delete(reportFile("okei-one", "AlphaIT"));

    Result except = check("--except", "StressIT,AlphaIT");
    assertThat(except.exitCode()).as(except.output()).isZero();
    Result only = check("--only", "BetaIT,DeltaIT");
    assertThat(only.exitCode()).as(only.output()).isZero();

    Files.delete(reportFile("okei-two", "DeltaIT"));
    Result missing = check("--only", "BetaIT,DeltaIT");
    assertThat(missing.exitCode()).isEqualTo(1);
    assertThat(missing.output()).contains("sem relatório: a.b.DeltaIT");
  }

  /** Com o nome errado, a classe certa ficaria sem conferência e sem aviso. */
  @ParameterizedTest
  @CsvSource({"--except, 'StressIT,RenamedIT'", "--only, 'AlphaIT,BetaIT,RenamedIT'"})
  void aClassOfTheArgumentThatDoesNotExistFails(String mode, String classes) throws Exception {
    Result result = check(mode, classes);

    assertThat(result.exitCode()).isEqualTo(1);
    assertThat(result.output())
        .contains("classe do argumento que não existe nos fontes: RenamedIT")
        .doesNotContain("sem relatório");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "<html/>", "<testsuite name=\"x\" tests=\"3\">"})
  void aReportThatCannotBeReadFails(String content) throws Exception {
    Files.writeString(reportFile("okei-one", "AlphaIT"), content);

    assertBuild(1, "não dá para ler");
  }

  /** O processo do teste morreu no meio da escrita, em qualquer ponto do arquivo. */
  @ParameterizedTest
  @CsvSource({
    "failsafe-reports, AlphaIT, ' errors='",
    "failsafe-reports, AlphaIT, ' skipped='",
    "failsafe-reports, AlphaIT, ' failures='",
    "failsafe-reports, AlphaIT, '  <properties/>'",
    "failsafe-reports, AlphaIT, </testsuite>",
    "surefire-reports, GammaTest, ' failures='",
    "surefire-reports, GammaTest, </testsuite>"
  })
  void aReportCutShortFails(String directory, String name, String cut) throws Exception {
    String whole = Files.readString(reportFile("okei-one", "AlphaIT"));
    Path report =
        Files.createDirectories(repository.resolve("okei-one/target").resolve(directory))
            .resolve("TEST-a.b." + name + ".xml");
    Files.writeString(report, whole.substring(0, whole.indexOf(cut)));

    assertBuild(1, "não dá para ler", "TEST-a.b." + name + ".xml");
  }

  /** O fechamento impresso por um teste não serve de fim do arquivo. */
  @Test
  void aClosingTagInTheOutputOfATestDoesNotCount() throws Exception {
    Path report = reportFile("okei-one", "AlphaIT");
    Files.writeString(report, Files.readString(report) + "<system-out>cortado");

    assertBuild(1, "não dá para ler", "TEST-a.b.AlphaIT.xml");
  }

  /** O texto impresso por um teste, com o fechamento do CDATA escapado como o Failsafe faz. */
  private static String printed(String text) {
    return "<system-out><![CDATA[" + text.replace("]]>", "]]]]><![CDATA[>") + "]]></system-out>";
  }

  /** O relatório com a conta de pulados dada, porque o texto impresso não entra nela. */
  private void casesWithSkips(String module, String name, int skipped, String... cases)
      throws IOException {
    cases(module, name, cases);
    Path report = reportFile(module, name);
    Files.writeString(
        report,
        Files.readString(report).replaceFirst(" skipped=\"\\d+\"", " skipped=\"" + skipped + "\""));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "</testcase>\n", "]]>\n", "]]></system-out></testcase>\n"})
  void aSkipThatATestPrintedIsNotASkip(String before) throws Exception {
    casesWithSkips(
        "okei-one", "AlphaIT", 0, with("other", printed(before + with("case9", "<skipped/>"))));

    assertBuild(0, "okei-one: 1 classes de integração, 1 casos executados");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "a.b.AlphaIT#case2",
        "</testcase>",
        "</testcase>\n<testcase name=\"case2\" classname=\"a.b.AlphaIT\" time=\"0.2\"/>",
        "]]></system-out></testcase>",
        "<![CDATA[ aberto </testcase>",
        "</testcase>\n</testsuite>\n"
      })
  void whatATestPrintedDoesNotHideASkip(String text) throws Exception {
    String message = "pulado fora de scripts/ci-allowed-skips.txt: a.b.AlphaIT#case2 (1)";
    for (String content : List.of(printed(text) + "<skipped/>", "<skipped/>" + printed(text))) {
      casesWithSkips("okei-one", "AlphaIT", 1, executed("case1"), with("case2", content));
      assertBuild(1, message);
    }

    casesWithSkips(
        "okei-one",
        "AlphaIT",
        1,
        with("case1", printed(text)),
        with("case2", "<skipped/>"),
        with("case3", printed(text)));
    assertBuild(1, message);
  }

  /** A conta fecharia: some um pulo real e aparece, no lugar, o impresso que está na lista. */
  @Test
  void aPrintedSkipOfTheListDoesNotReplaceARealOne() throws Exception {
    casesWithSkips(
        "okei-two",
        "BetaIT",
        1,
        with("case2", printed("</testcase>") + "<skipped/>"),
        with("case3", printed("</testcase>\n" + with("case1", "<skipped/>"))));

    assertBuild(1, "pulado fora de scripts/ci-allowed-skips.txt: a.b.BetaIT#case2 (1)");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "</testcase>\n", "]]>\n", "]]></system-out></testcase>\n"})
  void theRequiredCaseThatATestPrintedDoesNotCount(String before) throws Exception {
    String text = printed("AlphaIT#keepsApart\n" + before + executed("keepsApart"));
    casesWithSkips("okei-one", "AlphaIT", 0, with("other", text));
    assertCase(1, "ausente");

    source("okei-one", "AlphaIT", "class AlphaIT {\n  @Test void keepsApart() {}\n}");
    allowSkips(LISTED, "a.b.AlphaIT#keepsApart um motivo");
    for (String content : List.of(text + "<skipped/>", "<skipped/>" + text)) {
      casesWithSkips("okei-one", "AlphaIT", 1, with("other", text), with("keepsApart", content));
      assertCase(1, "pulado");
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "&#27;[31mvermelho",
        "<![CDATA[ aberto",
        "<testsuite name=\"x\" tests=\"9\" errors=\"1\" skipped=\"9\" failures=\"1\">"
      })
  void whatATestPrintedIsOnlyText(String text) throws Exception {
    casesWithSkips("okei-one", "AlphaIT", 0, with("other", printed(text)));

    assertBuild(0, "okei-one: 1 classes de integração, 1 casos executados");
  }

  /** Uma entidade poderia trazer um caso que não rodou, do próprio arquivo ou de outro. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "<!DOCTYPE testsuite [<!ENTITY caso \"<testcase name='keepsApart' time='1'/>\">]>",
        "<!DOCTYPE testsuite [<!ENTITY caso SYSTEM \"caso.xml\">]>",
        "<!DOCTYPE testsuite SYSTEM \"caso.dtd\">",
        ""
      })
  void aReportWithAnEntityFails(String doctype) throws Exception {
    Files.writeString(repository.resolve("caso.xml"), executed("keepsApart"));
    Files.writeString(
        reportFile("okei-one", "caso").resolveSibling("caso.xml"), executed("keepsApart"));
    Path report = reportFile("okei-one", "AlphaIT");
    Files.writeString(
        report,
        Files.readString(report)
            .replace("<testsuite ", doctype + "\n<testsuite ")
            .replace("</testsuite>", "&caso;\n</testsuite>"));

    assertBuild(1, "não dá para ler", "TEST-a.b.AlphaIT.xml");
  }

  /** Cortado no texto impresso, o arquivo pode terminar num fechamento que não é o dele. */
  @ParameterizedTest
  @CsvSource({"failsafe-reports, AlphaIT", "surefire-reports, GammaTest"})
  void aReportCutInsideTheOutputOfATestFails(String directory, String name) throws Exception {
    String green = Files.readString(reportFile("okei-one", "AlphaIT"));
    cases(
        "okei-one",
        "AlphaIT",
        with("other", printed(executed("keepsApart") + "\n</testsuite>\nresto")));
    String whole = Files.readString(reportFile("okei-one", "AlphaIT"));
    Files.writeString(reportFile("okei-one", "AlphaIT"), green);
    Path report =
        Files.createDirectories(repository.resolve("okei-one/target").resolve(directory))
            .resolve("TEST-a.b." + name + ".xml");
    Files.writeString(report, whole);
    assertBuild(0, "okei-one: 1 classes de integração");

    String end = "</testsuite>";
    Files.writeString(report, whole.substring(0, whole.indexOf(end) + end.length()));
    assertBuild(1, "não dá para ler", "TEST-a.b." + name + ".xml");
  }

  /** Sem o atributo, uma falha não apareceria na conta. */
  @ParameterizedTest
  @ValueSource(strings = {"tests", "errors", "skipped", "failures"})
  void aReportWithoutOneOfTheCountsFails(String count) throws Exception {
    Path report = reportFile("okei-one", "AlphaIT");
    Files.writeString(report, Files.readString(report).replaceFirst(" " + count + "=\"\\d+\"", ""));

    assertBuild(1, "não dá para ler", "TEST-a.b.AlphaIT.xml");
  }

  @Test
  void onlyModeExpectsExactlyTheGivenClass() throws Exception {
    assertThat(check("--only", "StressIT").exitCode()).isEqualTo(1);

    Files.delete(reportFile("okei-one", "AlphaIT"));
    Files.delete(reportFile("okei-two", "BetaIT"));
    assertThat(check("--only", "StressIT").output()).contains("sem relatório: a.b.StressIT");

    report("okei-one", "StressIT", 2, 0);
    Result result = check("--only", "StressIT");
    assertThat(result.exitCode()).as(result.output()).isZero();

    report("okei-one", "StressIT", 2, 2);
    assertThat(check("--only", "StressIT").output()).contains("nenhum caso executado");
  }

  @Test
  void onlyModeFailsWhenTheClassDoesNotExist() throws Exception {
    Files.delete(reportFile("okei-one", "AlphaIT"));
    Files.delete(reportFile("okei-two", "BetaIT"));

    Result result = check("--only", "RenamedIT");
    assertThat(result.exitCode()).isEqualTo(1);
    assertThat(result.output()).contains("nenhuma classe de integração para conferir");
  }

  @Test
  void wrongArgumentsAreRefused() throws Exception {
    for (String arguments :
        List.of(
            "",
            "--only",
            "--only ,",
            "--all XIT",
            "--only AlphaIT,",
            "--only AlphaIT,,BetaIT",
            "--only a.b.AlphaIT",
            "--only *IT",
            "--only AlphaIT --require-case",
            "--only AlphaIT --require-case AlphaIT",
            "--only AlphaIT --require-case AlphaIT#",
            "--only AlphaIT --require-case #keepsApart",
            "--only AlphaIT --require-case AlphaIT#keeps.*",
            "--only AlphaIT --require AlphaIT#keepsApart",
            "--only AlphaIT BetaIT")) {
      Result result = check(arguments.isEmpty() ? new String[0] : arguments.split(" "));
      assertThat(result.exitCode()).as(arguments).isEqualTo(2);
    }
    assertThat(check("--only", "").exitCode()).isEqualTo(2);
  }
}
