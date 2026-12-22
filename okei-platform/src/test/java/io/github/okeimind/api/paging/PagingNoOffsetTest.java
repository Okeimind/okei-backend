package io.github.okeimind.api.paging;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * A página vem da comparação de linha, nunca de {@code OFFSET} nem de {@code skip}. A varredura
 * cobre o pacote da paginação e toda classe de produção que usa o {@link PageSql} ou o {@link
 * PageRequest} (os repositórios das listagens): o fonte sem comentários, as constantes de texto da
 * classe compilada e as chamadas a métodos {@code skip}. As iscas de {@code pagingbaits} mostram
 * que a varredura acha as três formas e ignora o comentário.
 *
 * <p>O custo de uma página funda não tem critério automático: o plano da consulta depende do banco
 * e fica registrado à parte.
 */
class PagingNoOffsetTest {

  private static final String PAGING = "io.github.okeimind.api.paging";
  private static final Pattern OFFSET =
      Pattern.compile("(?i)(?<![A-Za-z0-9_])offset(?![A-Za-z0-9_])");
  private static final Pattern SKIP = Pattern.compile("(?<![A-Za-z0-9_])skip\\s*\\(");
  private static final Pattern BLOCK_COMMENT = Pattern.compile("(?s)/\\*.*?\\*/");
  private static final Pattern LINE_COMMENT = Pattern.compile("//[^\\n]*");

  @Test
  void pagingAndTheRepositoriesThatUseItHaveNoOffsetNorSkip() {
    JavaClasses production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("io.github.okeimind");

    Set<String> covered = covered(production);

    assertThat(covered)
        .contains(
            PAGING + ".PageSql",
            PAGING + ".PageRequest",
            PAGING + ".Paging",
            PAGING + ".CursorCodec");
    assertThat(findings(production, Path.of("src/main/java"))).isEmpty();
  }

  @Test
  void baitWithOffsetInTheSqlAndSkipOnTheListIsFound() {
    JavaClasses baits = new ClassFileImporter().importPackages("pagingbaits");

    assertThat(covered(baits))
        .containsExactlyInAnyOrder(
            "pagingbaits.OffsetListingRepository", "pagingbaits.KeysetListingRepository");
    assertThat(findings(baits, Path.of("src/test/java")))
        .containsExactlyInAnyOrder(
            "pagingbaits.OffsetListingRepository: OFFSET in the source",
            "pagingbaits.OffsetListingRepository: skip( in the source",
            "pagingbaits.OffsetListingRepository: OFFSET in the class constants",
            "pagingbaits.OffsetListingRepository: call to Stream.skip");
  }

  /** O pacote da paginação e as classes que dependem do SQL ou do pedido de página. */
  private static Set<String> covered(JavaClasses classes) {
    Set<String> covered = new TreeSet<>();
    for (JavaClass type : classes) {
      boolean usesPaging =
          type.getDirectDependenciesFromSelf().stream()
              .map(dependency -> dependency.getTargetClass().getBaseComponentType().getName())
              .anyMatch(
                  name -> name.equals(PAGING + ".PageSql") || name.equals(PAGING + ".PageRequest"));
      if ((type.getPackageName().equals(PAGING) || usesPaging) && !type.isNestedClass()) {
        covered.add(type.getName());
      }
    }
    return covered;
  }

  private static List<String> findings(JavaClasses classes, Path sources) {
    Set<String> covered = covered(classes);
    List<String> findings = new ArrayList<>();
    for (JavaClass type : classes) {
      String top =
          type.getName().contains("$")
              ? type.getName().substring(0, type.getName().indexOf('$'))
              : type.getName();
      if (!covered.contains(top)) {
        continue;
      }
      if (!type.isNestedClass()) {
        String code = withoutComments(source(sources, type));
        if (OFFSET.matcher(code).find()) {
          findings.add(type.getName() + ": OFFSET in the source");
        }
        if (SKIP.matcher(code).find()) {
          findings.add(type.getName() + ": skip( in the source");
        }
      }
      if (OFFSET.matcher(classFileText(type)).find()) {
        findings.add(top + ": OFFSET in the class constants");
      }
      List<JavaCodeUnitAccess<?>> calls = new ArrayList<>(type.getMethodCallsFromSelf());
      calls.addAll(type.getMethodReferencesFromSelf());
      for (JavaCodeUnitAccess<?> call : calls) {
        if (call.getName().equals("skip")) {
          findings.add(top + ": call to " + call.getTargetOwner().getSimpleName() + ".skip");
        }
      }
    }
    return findings;
  }

  private static String source(Path sources, JavaClass type) {
    Path file = sources.resolve(type.getName().replace('.', '/') + ".java");
    try {
      return Files.readString(file);
    } catch (IOException missing) {
      throw new UncheckedIOException("source not found for " + type.getName(), missing);
    }
  }

  private static String withoutComments(String code) {
    return LINE_COMMENT.matcher(BLOCK_COMMENT.matcher(code).replaceAll(" ")).replaceAll(" ");
  }

  /** Os bytes da classe compilada como texto: as constantes de texto ficam legíveis. */
  private static String classFileText(JavaClass type) {
    URI uri =
        type.getSource().orElseThrow(() -> new IllegalStateException(type.getName())).getUri();
    try (InputStream in = uri.toURL().openStream()) {
      return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }
}
