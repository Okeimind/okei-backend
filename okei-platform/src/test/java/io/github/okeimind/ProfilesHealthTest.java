package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * Sobe a aplicação em cada perfil de papel e confere que o health responde UP.
 *
 * <p>O servidor escuta só em {@code 127.0.0.1}, e a requisição vai a esse endereço. Com o servidor
 * em todas as interfaces, outro processo ouvindo em {@code 127.0.0.1} na mesma porta recebe a
 * requisição feita a {@code localhost} no macOS.
 */
class ProfilesHealthTest {

  @Nested
  @ActiveProfiles("api")
  class Api extends HealthCheck {
    Api() {
      super("api");
    }
  }

  @Nested
  @ActiveProfiles("worker")
  class Worker extends HealthCheck {
    Worker() {
      super("worker");
    }
  }

  @Nested
  @ActiveProfiles("seal")
  class Seal extends HealthCheck {
    Seal() {
      super("seal");
    }
  }

  @Nested
  @ActiveProfiles("validator")
  class Validator extends HealthCheck {
    Validator() {
      super("validator");
    }
  }

  @SpringBootTest(
      webEnvironment = WebEnvironment.RANDOM_PORT,
      properties = "server.address=" + HealthCheck.LOOPBACK)
  abstract static class HealthCheck {

    static final String LOOPBACK = "127.0.0.1";

    private final String profile;

    @LocalServerPort private int port;

    @Autowired private Environment environment;

    HealthCheck(String profile) {
      this.profile = profile;
    }

    @Test
    void startsWithTheRoleProfile() {
      assertThat(environment.getActiveProfiles()).containsExactly(profile);
      assertThat(environment.getProperty("okei.role")).isEqualTo(profile);
    }

    @Test
    void healthIsUp() throws Exception {
      try (HttpClient client = HttpClient.newHttpClient()) {
        HttpRequest request =
            HttpRequest.newBuilder(
                    URI.create("http://" + LOOPBACK + ":" + port + "/actuator/health"))
                .GET()
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
            .as("body %s, headers %s", response.body(), response.headers().map())
            .isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
      }
    }
  }
}
