package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Cada classe do pacote {@code api} e dos subpacotes tem um nome simples só seu: dois nomes iguais
 * em subpacotes diferentes fazem o leitor, o import e a busca apontarem para a classe errada. Só o
 * {@code package-info} se repete.
 */
class ApiClassNamesTest {

  private static final String API = "io.github.okeimind.api";

  /** Nomes simples de classe de topo que aparecem em mais de um pacote, com os pacotes. */
  private static Map<String, Set<String>> repeated(Iterable<JavaClass> classes) {
    Map<String, Set<String>> packages = new TreeMap<>();
    for (JavaClass type : classes) {
      if (type.isTopLevelClass() && !type.getSimpleName().equals("package-info")) {
        packages
            .computeIfAbsent(type.getSimpleName(), name -> new TreeSet<>())
            .add(type.getPackageName());
      }
    }
    packages.values().removeIf(found -> found.size() < 2);
    return packages;
  }

  @Test
  void noSimpleClassNameOfTheApiRepeatsInTwoPackages() {
    var classes =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(API);

    assertThat(classes.stream().map(JavaClass::getPackageName))
        .contains(API, API + ".error", API + ".json", API + ".internal.ratelimit");
    assertThat(repeated(classes)).isEmpty();
  }

  /** Controle: dois pacotes de iscas com uma classe de mesmo nome são apontados. */
  @Test
  void repeatedNameInTwoPackagesIsReported() {
    var baits =
        new ClassFileImporter()
            .importPackages("archfixtures.boundary.api.paging", "archfixtures.repeatednames");

    assertThat(repeated(baits))
        .containsOnlyKeys("PageSql")
        .containsEntry(
            "PageSql", Set.of("archfixtures.boundary.api.paging", "archfixtures.repeatednames"));
  }
}
