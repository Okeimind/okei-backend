package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;
import org.opentest4j.TestAbortedException;

/** O que acontece com os testes dos hooks sem um executável de que eles precisam. */
class HookTestRepositoryTest {

  private static final String MISSING = "okei-executavel-ausente";

  @Test
  void aMissingExecutableFailsInCi() {
    assertThatThrownBy(() -> HookTestRepository.requireOnPath(MISSING, true))
        .isInstanceOf(AssertionFailedError.class)
        .hasMessageContaining(MISSING + " não está no PATH");
  }

  @Test
  void aMissingExecutableSkipsOutsideCi() {
    assertThatThrownBy(() -> HookTestRepository.requireOnPath(MISSING, false))
        .isInstanceOf(TestAbortedException.class)
        .hasMessageContaining(MISSING + " não está no PATH");
  }

  @Test
  void anExecutableOnThePathIsAccepted() {
    assertThatCode(() -> HookTestRepository.requireOnPath("bash", true)).doesNotThrowAnyException();
  }
}
