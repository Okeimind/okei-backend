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

  /**
   * Credenciais do perfil {@code local} para o teste que o carrega sem o Compose, num papel que não
   * seja o {@code ops}. Nenhuma conexão as usa. Sem elas a subida é recusada: os testes não leem as
   * da máquina.
   */
  public static final String[] UNUSED_LOCAL_CREDENTIALS = {
    "OKEI_DB_ADMIN_PASSWORD=unused",
    "OKEI_DB_API_PASSWORD=unused",
    "OKEI_DB_WORKER_PASSWORD=unused",
    "OKEI_DB_SEAL_PASSWORD=unused",
    "OKEI_DB_VALIDATOR_PASSWORD=unused",
    "OKEI_KEYSTORE_DB_ADMIN_PASSWORD=unused",
    "OKEI_KEYSTORE_DB_APP_PASSWORD=unused",
    "OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD=unused",
    "OKEI_S3_ACCESS_KEY=unused",
    "OKEI_S3_SECRET_KEY=unused"
  };

  private TestEnvironments() {}
}
