package io.github.okeimind.testing;

/** Contêiner que não subiu no prazo, com o diagnóstico na mensagem. */
public final class ContainerStartupException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  ContainerStartupException(String diagnostic, Throwable cause) {
    super(diagnostic, cause);
  }
}
