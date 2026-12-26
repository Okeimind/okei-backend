package io.github.okeimind;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import io.github.okeimind.ops.TypedJobHandler;
import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.gate.CheckedPdf;
import io.github.okeimind.shared.pdf.gate.PdfGate;
import io.github.okeimind.shared.pdf.gate.PdfIntake;
import io.github.okeimind.shared.pdf.gate.PdfSource;
import io.github.okeimind.shared.pdf.gate.PdfUse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Todo PDF é aberto pela {@code PdfGate}, e o que ela confere é o que se usa.
 *
 * <p>Limites: reflexão não aparece para o ArchUnit, e a regra vê só o que as bibliotecas da lista
 * abrem por dentro. Os validadores do DSS, que também abrem PDF, ficam com quem trouxer o DSS para
 * a assinatura.
 */
class PdfGateRuleTest {

  private static final String ROOT = "io.github.okeimind";
  private static final String FIXTURES = "archfixtures.pdfgate";
  private static final String PDF = ".shared.pdf";
  private static final String GATE = ".shared.pdf.gate";

  /** Classes do PDFBox que abrem um PDF pelo modo tolerante, por fora ou por dentro. */
  private static final Set<String> LENIENT_OPENERS =
      Set.of(
          "org.apache.pdfbox.Loader",
          "org.apache.pdfbox.multipdf.PDFMergerUtility",
          "org.apache.pdfbox.multipdf.Overlay",
          "org.apache.pdfbox.pdmodel.interactive.digitalsignature.SignatureOptions",
          "org.apache.pdfbox.pdmodel.interactive.digitalsignature.visible.PDVisibleSignDesigner");

  private static final String PARSERS = "org.apache.pdfbox.pdfparser";

  /** O que a porta não recebe nem devolve: o PDF fora do tipo conferido. */
  private static final Set<String> RAW_CONTENT =
      Set.of(
          "[B",
          "java.io.InputStream",
          "java.io.File",
          "java.nio.file.Path",
          "java.nio.channels.FileChannel",
          "java.nio.ByteBuffer",
          "org.apache.pdfbox.io.RandomAccessRead",
          "org.apache.pdfbox.pdmodel.PDDocument",
          "eu.europa.esig.dss.model.DSSDocument");

  /** Módulos que chamam cada atalho. O resto entra pela conferência de entrada. */
  private static final Map<String, List<String>> SHORTCUTS =
      Map.of(
          PdfUse.class.getName() + ".reopen", List.of("files", "envelopes", "sealing"),
          PdfUse.class.getName() + ".openProduced", List.of("sealing"),
          PdfIntake.class.getName() + ".inMemory", List.of("validator", "sealing"),
          CheckedPdf.class.getName() + ".freedObjects", List.of("files"),
          BoundedPdf.class.getName() + ".freedObjects", List.of());

  /** O que cada método entrega aberto, e que quem chama precisa fechar. */
  private static final Map<String, String> OPENED =
      Map.of(
          PdfGate.class.getName() + ".enter", PdfUse.class.getName(),
          PdfUse.class.getName() + ".admit", CheckedPdf.class.getName(),
          PdfUse.class.getName() + ".reopen", CheckedPdf.class.getName(),
          PdfUse.class.getName() + ".openProduced", CheckedPdf.class.getName(),
          CheckedPdf.class.getName() + ".openRevision", BoundedPdf.class.getName());

  private static JavaClasses production() {
    return new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .withImportOption(location -> !location.contains("/io/github/okeimind/devtools/"))
        .withImportOption(new SealSignerArtifact())
        .importPackages(ROOT);
  }

  private interface Check {
    /** Os motivos da recusa da classe. */
    List<String> of(JavaClass origin);
  }

  private static ArchRule rule(String description, Check check) {
    return classes()
        .should(
            new ArchCondition<JavaClass>(description) {
              @Override
              public void check(JavaClass origin, ConditionEvents events) {
                for (String reason : check.of(origin)) {
                  events.add(
                      SimpleConditionEvent.violated(
                          origin, "Class <" + origin.getName() + "> " + reason));
                }
              }
            })
        .allowEmptyShould(true);
  }

  private static String name(JavaCodeUnitAccess<?> access) {
    return access.getTargetOwner().getName() + "." + access.getName();
  }

  private static List<JavaCodeUnitAccess<?>> accesses(JavaClass origin) {
    List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>();
    accesses.addAll(origin.getCodeUnitCallsFromSelf());
    accesses.addAll(origin.getCodeUnitReferencesFromSelf());
    return accesses;
  }

  static ArchRule nobodyUsesTheLenientOpeners() {
    return rule(
        "not open a PDF through the lenient mode of the library",
        origin ->
            origin.getDirectDependenciesFromSelf().stream()
                .map(Dependency::getTargetClass)
                .map(JavaClass::getName)
                .filter(LENIENT_OPENERS::contains)
                .distinct()
                .map(target -> "uses " + target)
                .toList());
  }

  static ArchRule parsersStayInTheBoundedPackage(String root) {
    return rule(
        "leave the PDFBox parsers to the bounded one",
        origin ->
            origin.getPackageName().equals(root + PDF)
                ? List.of()
                : origin.getDirectDependenciesFromSelf().stream()
                    .map(Dependency::getTargetClass)
                    .filter(target -> target.getPackageName().startsWith(PARSERS))
                    .map(target -> "uses " + target.getName())
                    .distinct()
                    .toList());
  }

  static ArchRule onlyTheGateOpensTheBoundedPdf(String root) {
    Set<String> openings =
        Set.of(BoundedPdf.class.getName() + ".open", BoundedPdf.class.getName() + ".openInside");
    return rule(
        "open a PDF only through the gate",
        origin ->
            Set.of(root + PDF, root + GATE).contains(origin.getPackageName())
                ? List.of()
                : accesses(origin).stream()
                    .map(PdfGateRuleTest::name)
                    .filter(openings::contains)
                    .map(target -> "calls " + target)
                    .toList());
  }

  /** O {@code PdfSource.read} preenche um buffer de quem chama, e o PDFBox recebe o documento. */
  static ArchRule theGateHandlesOnlyTheCheckedType(String root) {
    return rule(
        "neither take nor give a PDF outside the checked type",
        origin -> {
          List<String> reasons = new ArrayList<>();
          if (!origin.getPackageName().equals(root + GATE)
              || !origin.getModifiers().contains(JavaModifier.PUBLIC)) {
            return reasons;
          }
          for (JavaCodeUnit unit : origin.getCodeUnits()) {
            if (!unit.getModifiers().contains(JavaModifier.PUBLIC)) {
              continue;
            }
            if (!unit.getOwner().getName().equals(PdfSource.class.getName())) {
              unit.getRawParameterTypes().stream()
                  .map(JavaClass::getName)
                  .filter(RAW_CONTENT::contains)
                  .forEach(type -> reasons.add("takes " + type + " in " + unit.getName()));
            }
            String returned = unit.getRawReturnType().getName();
            if (RAW_CONTENT.contains(returned)
                && !unit.getFullName().equals(CheckedPdf.class.getName() + ".document()")) {
              reasons.add("returns " + returned + " from " + unit.getName());
            }
          }
          return reasons;
        });
  }

  static ArchRule onlyTheListedModulesTakeAShortcut(String root) {
    return rule(
        "enter through the full check unless listed",
        origin ->
            ArchitectureTest.isUnder(root + GATE, origin.getPackageName())
                ? List.of()
                : accesses(origin).stream()
                    .map(PdfGateRuleTest::name)
                    .filter(SHORTCUTS::containsKey)
                    .filter(target ->
                        SHORTCUTS.get(target).stream()
                            .noneMatch(module ->
                                ArchitectureTest.isUnder(
                                    root + "." + module, origin.getPackageName())))
                    .map(target -> "calls " + target)
                    .toList());
  }

  /**
   * O {@code try} com recursos vira, no mesmo método, dois fechamentos por recurso, o do fim normal
   * e o da falha, e um {@code addSuppressed}. A referência de método entregaria o recurso a quem a
   * regra não vê.
   */
  static ArchRule everythingOpenedIsClosedByATry(String root) {
    return rule(
        "close with try-with-resources what the gate opens",
        origin -> {
          List<String> reasons = new ArrayList<>();
          if (ArchitectureTest.isUnder(root + GATE, origin.getPackageName())) {
            return reasons;
          }
          origin.getCodeUnitReferencesFromSelf().stream()
              .map(PdfGateRuleTest::name)
              .filter(OPENED::containsKey)
              .forEach(target -> reasons.add("refers to " + target));
          for (JavaCodeUnit unit : origin.getCodeUnits()) {
            List<String> calls =
                unit.getCallsFromSelf().stream().map(PdfGateRuleTest::name).toList();
            for (String type : Set.copyOf(OPENED.values())) {
              long opened = calls.stream().filter(call -> type.equals(OPENED.get(call))).count();
              long closed = calls.stream().filter((type + ".close")::equals).count();
              long suppressed =
                  calls.stream().filter(call -> call.endsWith(".addSuppressed")).count();
              if (closed < 2 * opened || suppressed < opened) {
                reasons.add("leaves " + type + " open in " + unit.getName());
              }
            }
          }
          return reasons;
        });
  }

  /** Só o papel do selo tem tratador de job e a porta. Os outros tratadores rodam no worker. */
  static ArchRule workerJobsDoNotReachPdfBox(String root) {
    return rule(
        "not reach PDFBox from a worker job",
        origin -> {
          List<String> reasons = new ArrayList<>();
          if (origin.isInterface()
              || !ArchitectureTest.isSubtypeOf(origin, TypedJobHandler.class.getName())
              || ArchitectureTest.isUnder(root + ".sealing", origin.getPackageName())) {
            return reasons;
          }
          ArchitectureTest.forEachReachedClass(
              root,
              origin,
              type -> false,
              type -> !ArchitectureTest.isSubtypeOf(type, TypedJobHandler.class.getName()),
              (path, type) -> {
                if (type.getDirectDependenciesFromSelf().stream()
                    .anyMatch(dependency ->
                        ArchitectureTest.isUnder(
                            "org.apache.pdfbox", dependency.getTargetClass().getPackageName()))) {
                  reasons.add("reaches PDFBox through " + path);
                }
              });
          return reasons;
        });
  }

  static Stream<Named<ArchRule>> productionRules() {
    return Stream.of(
            nobodyUsesTheLenientOpeners(),
            parsersStayInTheBoundedPackage(ROOT),
            onlyTheGateOpensTheBoundedPdf(ROOT),
            theGateHandlesOnlyTheCheckedType(ROOT),
            onlyTheListedModulesTakeAShortcut(ROOT),
            everythingOpenedIsClosedByATry(ROOT),
            workerJobsDoNotReachPdfBox(ROOT))
        .map(rule -> Named.of(rule.getDescription(), rule));
  }

  @ParameterizedTest
  @MethodSource("productionRules")
  void productionFollowsTheRule(ArchRule rule) {
    rule.check(production());
  }

  private static void assertOnly(ArchRule rule, String... baits) {
    JavaClasses fixtures = new ClassFileImporter().importPackages(FIXTURES);
    assertThatThrownBy(() -> rule.check(fixtures))
        .isInstanceOf(AssertionError.class)
        .satisfies(error -> {
          List<String> named =
              java.util.regex.Pattern.compile("Class <" + FIXTURES + "\\.([\\w.]+)>")
                  .matcher(error.getMessage())
                  .results()
                  .map(match -> match.group(1))
                  .distinct()
                  .toList();
          assertThat(named).containsExactlyInAnyOrder(baits);
        });
  }

  @Test
  void theLenientOpenersAreRejectedAlsoInTheGate() {
    assertOnly(
        nobodyUsesTheLenientOpeners(),
        "envelopes.DirectLoader",
        "envelopes.HiddenLoader",
        "shared.pdf.gate.SecondLoader");
  }

  @Test
  void aParserOutsideTheBoundedPackageIsRejected() {
    assertOnly(
        parsersStayInTheBoundedPackage(FIXTURES),
        "envelopes.DirectParser",
        "envelopes.ExtendedParser");
  }

  @Test
  void openingTheBoundedPdfOutsideTheGateIsRejected() {
    assertOnly(onlyTheGateOpensTheBoundedPdf(FIXTURES), "envelopes.GateBypass");
  }

  @Test
  void aGateThatTakesOrGivesRawContentIsRejected() {
    ArchRule rule = theGateHandlesOnlyTheCheckedType(FIXTURES);
    assertOnly(rule, "shared.pdf.gate.OpenGate");
    assertThatThrownBy(
            () -> rule.check(new ClassFileImporter().importPackages(FIXTURES + ".shared")))
        .hasMessageContainingAll(
            "takes [B in <init>",
            "takes [B in array",
            "takes java.io.InputStream in stream",
            "takes java.io.File in file",
            "takes java.nio.file.Path in path",
            "takes org.apache.pdfbox.pdmodel.PDDocument in document",
            "takes eu.europa.esig.dss.model.DSSDocument in library",
            "returns [B from bytes")
        .message()
        .doesNotContain("internal");
  }

  @Test
  void aShortcutOutsideTheListIsRejected() {
    assertOnly(
        onlyTheListedModulesTakeAShortcut(FIXTURES),
        "envelopes.FreedReader",
        "envelopes.MemoryUpload",
        "envelopes.OwnProduct",
        "validator.PublicReopen");
  }

  @Test
  void whatIsNotClosedByATryIsRejected() {
    assertOnly(
        everythingOpenedIsClosedByATry(FIXTURES),
        "envelopes.UseWithoutTry",
        "envelopes.PdfWithoutTry",
        "envelopes.UseReference");
  }

  @Test
  void aWorkerJobThatReachesPdfBoxIsRejected() {
    assertOnly(workerJobsDoNotReachPdfBox(FIXTURES), "webhooks.ReadingJob");
  }

  /** As regras citam métodos por nome; um nome que mudou deixaria a regra sem ver nada. */
  @Test
  void theMethodsTheRulesNameExist() {
    JavaClasses production = production();
    Stream.concat(SHORTCUTS.keySet().stream(), OPENED.keySet().stream())
        .forEach(method -> {
          int dot = method.lastIndexOf('.');
          assertThat(production.get(method.substring(0, dot)).getMethods())
              .extracting(JavaMethod::getName)
              .contains(method.substring(dot + 1));
        });
    for (String type : LENIENT_OPENERS) {
      assertThat(getClass().getClassLoader().getResource(type.replace('.', '/') + ".class"))
          .as(type)
          .isNotNull();
    }
  }
}
