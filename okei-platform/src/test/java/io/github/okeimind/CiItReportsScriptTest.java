package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.CappedCommand.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** O scripts/check-it-reports.sh num repositório de mentira com dois módulos. */
class CiItReportsScriptTest {

  @TempDir private Path repository;

  @BeforeEach
  void everyClassRan() throws IOException {
    source("okei-one", "AlphaIT", "class AlphaIT {}");
    source("okei-one", "StressIT", "public class StressIT {}");
    source("okei-one", "GammaTest", "class GammaTest {}");
    source("okei-two", "BetaIT", "final class BetaIT extends Base {}");
    Files.createDirectories(repository.resolve("okei-three/src/main/java"));
    report("okei-one", "AlphaIT", 3, 0);
    report("okei-two", "BetaIT", 2, 1);
    allowSkips("a.b.BetaIT um caso depende do sistema operacional");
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

  private void report(String module, String name, int tests, int skipped) throws IOException {
    Files.writeString(
        reportFile(module, name),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuite version="3.0.2" name="a.b.%s" time="1.5" tests="%d" errors="0" skipped="%d" failures="0">
          <properties/>
        </testsuite>
        """
            .formatted(name, tests, skipped));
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

    assertBuild(1, "todos os casos pulados: a.b.AlphaIT", "nenhum caso executado");
  }

  /** Um caso pulado já conta, mesmo com o resto da classe e do módulo executados. */
  @ParameterizedTest
  @CsvSource({
    "14, 14, todos os casos pulados: a.b.DeltaIT",
    "14, 1, 'casos pulados: a.b.DeltaIT, 1 de 14'"
  })
  void aClassSkippedOutsideTheListFails(int tests, int skipped, String shown) throws Exception {
    source("okei-one", "DeltaIT", "class DeltaIT {}");
    report("okei-one", "DeltaIT", tests, skipped);

    assertBuild(1, shown, "classe pulada fora de scripts/ci-allowed-skips.txt: a.b.DeltaIT");

    allowSkips("a.b.BetaIT um caso depende do sistema", "a.b.DeltaIT depende de um serviço");
    assertBuild(0, shown);
  }

  @Test
  void aSkippedNestedClassCountsForTheOuterOne() throws Exception {
    report("okei-one", "AlphaIT$Inner", 2, 2);

    assertBuild(1, "casos pulados: a.b.AlphaIT, 2 de 5", "fora de scripts/ci-allowed-skips.txt");
  }

  @Test
  void noSkipAndAnEmptyListPass() throws Exception {
    report("okei-two", "BetaIT", 2, 0);
    allowSkips();

    assertBuild(0, "2 casos executados");
  }

  /** A linha que sobrou de um pulo antigo esconderia o próximo. */
  @Test
  void aListedClassThatSkippedNothingFails() throws Exception {
    report("okei-two", "BetaIT", 2, 0);

    assertBuild(1, "na lista de classes puladas, mas nada foi pulado: a.b.BetaIT");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", " \t ", "\r", " -", " ..."})
  void aListedClassWithoutAReasonFails(String reason) throws Exception {
    allowSkips("a.b.BetaIT" + reason);

    assertBuild(1, "classe sem motivo: a.b.BetaIT");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"a.b.RenamedIT", "BetaIT", "a.c.BetaIT", "a.b.*", "a.b.Beta?T", "../BetaIT"})
  void aListedNameThatIsNotAClassOfTheSourcesFails(String name) throws Exception {
    allowSkips("a.b.BetaIT um caso depende do sistema", name + " motivo escrito");

    assertBuild(1, "classe que não existe nos fontes: " + name);
  }

  @Test
  void aClassListedTwiceFails() throws Exception {
    allowSkips("a.b.BetaIT um motivo", "a.b.BetaIT outro motivo");

    assertBuild(1, "classe repetida: a.b.BetaIT");
  }

  @Test
  void aMissingListFails() throws Exception {
    Files.delete(repository.resolve("scripts/ci-allowed-skips.txt"));

    assertBuild(1, "scripts/ci-allowed-skips.txt não existe");
  }

  /** O filtro do Maven deixou a classe da lista de fora, e isso não é pulo nem linha velha. */
  @Test
  void aListedClassThatThisJobDoesNotRunIsNotStale() throws Exception {
    Files.delete(reportFile("okei-one", "AlphaIT"));
    Files.delete(reportFile("okei-two", "BetaIT"));
    report("okei-one", "StressIT", 2, 0);

    Result result = check("--only", "StressIT");

    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(result.output()).doesNotContain("BetaIT");
  }

  private void cases(String name, String... cases) throws IOException {
    Files.writeString(
        reportFile("okei-one", name),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuite version="3.0.2" name="a.b.%s" time="1.5" tests="%d" errors="0" skipped="0" failures="0">
        %s
        </testsuite>
        """
            .formatted(name, cases.length, String.join("\n", cases)));
  }

  private static String executed(String name) {
    return "  <testcase name=\"" + name + "\" classname=\"a.b.AlphaIT\" time=\"0.2\"/>";
  }

  /** O caso com o que o Failsafe escreve dentro dele. */
  private static String with(String name, String content) {
    return executed(name).replace("/>", ">\n    " + content + "\n  </testcase>");
  }

  private void assertCase(int exitCode, String state) throws Exception {
    Result result = check("--except", "StressIT", "--require-case", "AlphaIT#keepsApart");
    assertThat(result.exitCode()).as(result.output()).isEqualTo(exitCode);
    assertThat(result.output()).contains("caso exigido " + state + ": AlphaIT#keepsApart");
  }

  @Test
  void theRequiredCaseThatRanPasses() throws Exception {
    cases("AlphaIT", executed("other"), executed("keepsApart"));
    assertCase(0, "executado");

    cases("AlphaIT", with("other", "<system-out>x</system-out>"), executed("keepsApart(int)[1]"));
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
    cases("AlphaIT", executed("other"), with("keepsApart", content), executed("last"));

    assertCase(1, state);
  }

  /** Um caso parametrizado com uma repetição pulada não provou tudo. */
  @Test
  void oneSkippedRepetitionOfTheRequiredCaseFails() throws Exception {
    cases("AlphaIT", executed("keepsApart(int)[1]"), with("keepsApart(int)[2]", "<skipped/>"));

    assertCase(1, "pulado");
  }

  /** O nome tem de ser o do caso, nos relatórios da classe, e não no que um teste imprimiu. */
  @Test
  void theRequiredCaseThatIsNotInTheReportOfItsClassFails() throws Exception {
    assertCase(1, "ausente");

    cases("AlphaIT", executed("keepsApartRenamed"), executed("alsoKeepsApart"));
    assertCase(1, "ausente");

    cases(
        "AlphaIT",
        with("other", "<system-out><![CDATA[\n" + executed("keepsApart") + "\n]]></system-out>"));
    assertCase(1, "ausente");

    source("okei-one", "DeltaIT", "class DeltaIT {}");
    cases("DeltaIT", executed("keepsApart"));
    assertCase(1, "ausente");
  }

  /** Só o relatório da classe exigida conta, inclusive quando outra termina com o mesmo nome. */
  @Test
  void theRequiredCaseOfAClassThatDidNotRunFails() throws Exception {
    source("okei-one", "OtherAlphaIT", "class OtherAlphaIT {}");
    Files.delete(reportFile("okei-one", "AlphaIT"));
    cases("OtherAlphaIT", executed("keepsApart"));

    assertCase(1, "ausente");
  }

  @Test
  void theRequiredCaseInANestedClassPasses() throws Exception {
    cases("AlphaIT$Inner", executed("keepsApart"));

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
