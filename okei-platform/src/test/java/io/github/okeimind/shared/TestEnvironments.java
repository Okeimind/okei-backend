package io.github.okeimind.shared;

/**
 * Propriedades dos testes que sobem a aplicação. A {@code okei.environment} é obrigatória em toda
 * subida e nenhum {@code application*.yml} do artefato a define, então cada teste de contexto
 * declara a sua. O teste que sobe o servidor web declara também {@link #LOOPBACK_ONLY}.
 */
public final class TestEnvironments {

  /** Fora do modo local, como numa implantação: nenhum adaptador local, guardas ligadas. */
  public static final String OUTSIDE_LOCAL_MODE = "okei.environment=production";

  /** Modo local do Compose, junto do perfil {@code local}. */
  public static final String LOCAL = "okei.environment=local";

  /** Modo local dos testes, junto do perfil {@code test}. */
  public static final String TEST = "okei.environment=test";

  /**
   * O servidor de teste escuta só em {@code 127.0.0.1}. Em todas as interfaces, o macOS pode
   * sortear uma porta que outro programa já ocupa em {@code 127.0.0.1}, e é ele quem responde ao
   * teste. No endereço certo, o sistema não sorteia porta tomada.
   */
  public static final String LOOPBACK_ONLY = "server.address=127.0.0.1";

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
