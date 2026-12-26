package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.ratelimit.RateLimitHeaders;
import io.github.okeimind.shared.TestEnvironments;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;

/**
 * Armazenamento dos baldes no PostgreSQL, pelo papel real {@code app_api}: a linha guarda só o
 * resumo HMAC de 32 bytes, o estado e o vencimento pelo relógio da aplicação, nunca o identificador
 * da credencial; os outros papéis de runtime não leem a tabela; com a linha travada por outra
 * transação ou com a tabela ausente, quem decide é o balde local, com o último saldo visto, e
 * nenhuma conexão fica presa; e com o pool do negócio reduzido a uma conexão, 50 requisições
 * simultâneas terminam sem impasse no prazo de produção.
 */
class RateLimitStoreIT extends ApiTestBase {

  @Autowired MeterRegistry meters;

  @Test
  void rowKeepsOnlyTheHmacTheStateAndTheExpiry() throws Exception {
    UUID credential = f.x1Key.id();

    HttpResponse<String> response = http.get("/v1/test/baits", bearer(f.x1Key));

    assertThat(response.statusCode()).isEqualTo(200);
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT key_hmac, state, expires_at FROM public.rate_limit_bucket")) {
      assertThat(rows.next()).isTrue();
      byte[] key = rows.getBytes(1);
      byte[] state = rows.getBytes(2);
      OffsetDateTime expires = rows.getObject(3, OffsetDateTime.class);
      assertThat(rows.next()).isFalse();

      assertThat(key).hasSize(32);
      assertThat(state).isNotEmpty();
      // Uma ficha gasta volta em 100 ms pelo relógio simulado.
      assertThat(expires.toInstant()).isEqualTo(clock.instant().plusMillis(100));
      for (byte[] plain : identifiersOf(credential)) {
        assertThat(contains(key, plain)).isFalse();
        assertThat(contains(state, plain)).isFalse();
      }
    }
  }

  @Test
  void otherRuntimeRolesCannotReadTheBuckets() throws Exception {
    http.get("/v1/test/baits", bearer(f.x1Key));
    for (String role : List.of("app_worker", "app_seal", "app_validator")) {
      try (Connection connection =
              DriverManager.getConnection(db.jdbcUrl(), role, db.passwordOf(role));
          Statement statement = connection.createStatement()) {
        assertThatThrownBy(() -> statement.executeQuery("SELECT * FROM public.rate_limit_bucket"))
            .as(role)
            .isInstanceOf(SQLException.class)
            .satisfies(
                error -> assertThat(((SQLException) error).getSQLState()).isEqualTo("42501"));
      }
    }
  }

  /**
   * A trava de outra transação passa do {@code lock_timeout} do pool do limitador: a disputa
   * ({@code contended}) é decidida pelo balde local, que nasce com o último saldo visto no global.
   * Solta a trava, o balde global volta a decidir.
   */
  @Test
  void rowLockedByAnotherTransactionIsDecidedByTheLocalBucket() throws Exception {
    String key = bearer(f.x2Key);
    assertThat(http.get("/v1/test/baits", key).headers().firstValue(RateLimitHeaders.REMAINING))
        .contains("99");
    double before = failures("contended");

    HttpResponse<String> duringTheLock;
    try (Connection admin = db.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.executeQuery("SELECT * FROM public.rate_limit_bucket FOR UPDATE").close();
        duringTheLock = http.get("/v1/test/baits", key);
      } finally {
        admin.rollback();
      }
    }

    assertThat(duringTheLock.statusCode()).isEqualTo(200);
    assertThat(duringTheLock.headers().firstValue(RateLimitHeaders.REMAINING)).contains("98");
    assertThat(failures("contended") - before).isEqualTo(1);
    assertThat(db.activeConnectionsOf("app_api", "rate_limit_bucket")).isZero();
    assertThat(http.get("/v1/test/baits", key).headers().firstValue(RateLimitHeaders.REMAINING))
        .contains("98");
  }

  /**
   * Tabela ausente: {@code unavailable}, decidido pelo balde local, que nasce com o último saldo
   * visto (99 depois da primeira requisição): passam mais 99, e a seguinte recebe 429.
   */
  @Test
  void missingTableIsDecidedByTheLocalBucket() throws Exception {
    String key = bearer(f.y1Key);
    assertThat(http.get("/v1/test/baits", key).headers().firstValue(RateLimitHeaders.REMAINING))
        .contains("99");
    double before = failures("unavailable");
    List<HttpResponse<String>> responses = new ArrayList<>();
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("ALTER TABLE public.rate_limit_bucket RENAME TO rate_limit_bucket_away");
      try {
        for (int i = 0; i < 100; i++) {
          responses.add(http.get("/v1/test/baits", key));
        }
      } finally {
        statement.execute("ALTER TABLE public.rate_limit_bucket_away RENAME TO rate_limit_bucket");
      }
    }

    for (int i = 0; i < 99; i++) {
      assertThat(responses.get(i).statusCode()).as("request %d", i + 1).isEqualTo(200);
      assertThat(responses.get(i).headers().firstValue(RateLimitHeaders.REMAINING))
          .contains(Integer.toString(98 - i));
    }
    HttpResponse<String> refused = responses.get(99);
    assertThat(refused.statusCode()).isEqualTo(429);
    assertThat(refused.headers().firstValue("Retry-After")).contains("1");
    assertThat(failures("unavailable") - before).isEqualTo(100);
  }

  private double failures(String result) {
    return meters
        .find("okei.ratelimit.store_failure")
        .tags("bucket", "credential", "result", result)
        .counters()
        .stream()
        .mapToDouble(counter -> counter.count())
        .sum();
  }

  /** O identificador da credencial como texto, sem hífens e em bytes. */
  private static List<byte[]> identifiersOf(UUID id) {
    ByteBuffer bytes = ByteBuffer.allocate(16);
    bytes.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
    return List.of(
        id.toString().getBytes(StandardCharsets.UTF_8),
        id.toString().replace("-", "").getBytes(StandardCharsets.UTF_8),
        bytes.array());
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    return HexFormat.of().formatHex(haystack).contains(HexFormat.of().formatHex(needle));
  }

  /**
   * Pool do negócio com uma conexão e o Tomcat com 64 threads, com o prazo de produção (200 ms): o
   * limitador tem o pool dele e não disputa a única conexão do negócio.
   */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @ApiRole
  @SpringBootTest(
      webEnvironment = WebEnvironment.RANDOM_PORT,
      properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
  @Import(ApiTestConfiguration.class)
  class OneBusinessConnection {

    private static final int REQUESTS = 50;

    @LocalServerPort int port;

    @DynamicPropertySource
    static void oneConnection(DynamicPropertyRegistry registry) {
      ApiTestDatabase.register(registry, 1, 64);
    }

    @BeforeEach
    void clearBuckets() {
      ApiTestDatabase.get().clearRateLimitBuckets();
    }

    @Test
    void fiftySimultaneousRequestsFinishWithoutDeadlock() throws Exception {
      ApiHttp client = new ApiHttp(port);
      String key = bearer(ApiTestDatabase.get().fixtures().z1Key);
      CyclicBarrier start = new CyclicBarrier(REQUESTS);
      ExecutorService executor = Executors.newFixedThreadPool(REQUESTS);
      List<Future<HttpResponse<String>>> futures = new ArrayList<>();
      try {
        for (int i = 0; i < REQUESTS; i++) {
          futures.add(
              executor.submit(() -> {
                start.await(20, TimeUnit.SECONDS);
                return client.get("/v1/test/baits", key);
              }));
        }
        for (Future<HttpResponse<String>> future : futures) {
          HttpResponse<String> response = future.get(60, TimeUnit.SECONDS);
          assertThat(response.statusCode()).isEqualTo(200);
          assertThat(response.headers().firstValue(RateLimitHeaders.REMAINING)).isPresent();
        }
      } finally {
        executor.shutdownNow();
      }
    }
  }
}
