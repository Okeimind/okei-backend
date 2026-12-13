package io.github.okeimind.shared;

/**
 * Valores de {@code okei.environment} dos testes que sobem a aplicação. A propriedade é obrigatória
 * em toda subida e nenhum {@code application*.yml} do artefato a define, então cada teste de
 * contexto declara a sua.
 */
public final class TestEnvironments {

  /** Fora do modo local, como numa implantação: nenhum adaptador local, guardas ligadas. */
  public static final String OUTSIDE_LOCAL_MODE = "okei.environment=production";

  /** Modo local do Compose, junto do perfil {@code local}. */
  public static final String LOCAL = "okei.environment=local";

  /** Modo local dos testes, junto do perfil {@code test}. */
  public static final String TEST = "okei.environment=test";

  private TestEnvironments() {}
}
