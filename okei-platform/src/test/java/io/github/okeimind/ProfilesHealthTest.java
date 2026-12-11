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

/** Sobe a aplicação em cada perfil de papel e confere que o health responde UP. */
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

  @SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
  abstract static class HealthCheck {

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
            HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health"))
                .GET()
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
      }
    }
  }
}
