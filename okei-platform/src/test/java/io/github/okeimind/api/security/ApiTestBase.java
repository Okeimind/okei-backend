package io.github.okeimind.api.security;

import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.security.ApiTestConfiguration.CountingAuthenticator;
import io.github.okeimind.api.security.ApiTestConfiguration.RecordingDataSource;
import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TestEnvironments;
import java.time.Duration;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Base dos testes da API: a aplicação inteira, com servidor HTTP real em porta livre, a cadeia de
 * segurança de produção, o banco de {@link ApiTestDatabase} acessado como {@code app_api}, o
 * relógio simulado e o controller de teste.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import(ApiTestConfiguration.class)
@ApiRole
abstract class ApiTestBase {

  /** Tempo que garante a recarga do cache de credenciais (15 s) com folga. */
  static final Duration PAST_THE_CACHE = Duration.ofSeconds(16);

  @LocalServerPort int port;

  @Autowired MutableClock clock;

  @Autowired ApiKeyAuthenticator authenticator;

  @Autowired DataSource dataSource;

  ApiHttp http;
  ApiTestDatabase db;
  ApiFixtures f;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    ApiTestDatabase.register(registry);
    // Quem confere o saldo exato não pode cair no balde local por lentidão da máquina. Os valores
    // de produção ficam com o RateLimitConcurrencyIT e o OneBusinessConnection.
    registry.add("okei.api.rate-limit.statement-timeout", () -> "5s");
    registry.add("okei.api.rate-limit.store-timeout", () -> "5s");
    registry.add("okei.api.rate-limit.socket-timeout", () -> "10s");
  }

  @BeforeEach
  void setUpApiTest() {
    http = new ApiHttp(port);
    db = ApiTestDatabase.get();
    f = db.fixtures();
    db.clearRateLimitBuckets();
  }

  CountingAuthenticator counting() {
    return (CountingAuthenticator) authenticator;
  }

  RecordingDataSource recording() {
    return (RecordingDataSource) dataSource;
  }

  /** Faz o cache esquecer toda entrada carregada até agora. */
  void passTheCache() {
    clock.advance(PAST_THE_CACHE);
  }
}
