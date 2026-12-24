package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.HookTestRepository.Result;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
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
    Process process =
        new ProcessBuilder(command)
            .directory(repository.toFile())
            .redirectErrorStream(true)
            .start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
    return new Result(process.exitValue(), output);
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

  /** O teste do ambiente local é pulado no CI: a classe aparece na saída e não derruba o job. */
  @Test
  void aSkippedClassIsShownWhenOthersRan() throws Exception {
    source("okei-one", "DeltaIT", "class DeltaIT {}");
    report("okei-one", "DeltaIT", 14, 14);

    assertBuild(0, "todos os casos pulados: a.b.DeltaIT");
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
    for (String[] arguments : new String[][] {{}, {"--only"}, {"--only", ""}, {"--all", "XIT"}}) {
      assertThat(check(arguments).exitCode()).isEqualTo(2);
    }
  }
}
