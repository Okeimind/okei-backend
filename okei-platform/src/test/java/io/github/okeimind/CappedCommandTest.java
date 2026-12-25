package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Nenhum teste lê a saída de um processo por conta própria. Ler tudo antes de contar o tempo deixa
 * o teto sem efeito: a leitura só termina quando o último processo com a saída aberta sai.
 */
class CappedCommandTest {

  private static final Set<String> OUTPUT = Set.of("getInputStream", "inputReader");

  /**
   * Testes de integração que ainda leem por conta própria. Quem sair desta lista não volta. O
   * OutboundHttpIT já tem prazo: outra thread encerra o processo dele.
   */
  private static final Set<String> PENDING = Set.of("OutboundHttpIT", "RunbookRestoreIT");

  @Test
  void onlyTheCappedCommandReadsTheOutputOfAProcess() {
    JavaClasses classes = new ClassFileImporter().importPackages("io.github.okeimind");

    Set<String> readers = new TreeSet<>();
    for (JavaClass type : classes) {
      if (type.getAccessesFromSelf().stream()
          .anyMatch(access ->
              access.getTargetOwner().isEquivalentTo(Process.class)
                  && OUTPUT.contains(access.getTarget().getName()))) {
        readers.add(outermost(type).getSimpleName());
      }
    }

    Set<String> expected = new TreeSet<>(PENDING);
    expected.add(CappedCommand.class.getSimpleName());
    assertThat(readers).isEqualTo(expected);
  }

  private static JavaClass outermost(JavaClass type) {
    return type.getEnclosingClass().map(CappedCommandTest::outermost).orElse(type);
  }
}
