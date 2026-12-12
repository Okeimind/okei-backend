package io.github.okeimind.ops.logging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Instalação do handler padrão de exceção não tratada. */
class UncaughtExceptionLoggerTest {

  private Thread.UncaughtExceptionHandler original;

  @BeforeEach
  void saveTheDefaultHandler() {
    original = Thread.getDefaultUncaughtExceptionHandler();
  }

  @AfterEach
  void restoreTheDefaultHandler() {
    Thread.setDefaultUncaughtExceptionHandler(original);
  }

  @Test
  void installsItselfWhenNoDefaultHandlerExists() {
    Thread.setDefaultUncaughtExceptionHandler(null);

    assertThat(UncaughtExceptionLogger.install()).isTrue();
    assertThat(Thread.getDefaultUncaughtExceptionHandler())
        .isInstanceOf(UncaughtExceptionLogger.class);
    assertThat(UncaughtExceptionLogger.install()).isTrue();
  }

  @Test
  void keepsAHandlerInstalledByAnotherLibrary() {
    Thread.UncaughtExceptionHandler library = (thread, error) -> {};
    Thread.setDefaultUncaughtExceptionHandler(library);

    assertThat(UncaughtExceptionLogger.install()).isFalse();
    assertThat(Thread.getDefaultUncaughtExceptionHandler()).isSameAs(library);
  }
}
