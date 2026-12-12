package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.TimestampPort;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.Set;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Sobe a aplicação em cada perfil de papel e confere que o health responde UP e que a porta do
 * carimbo do tempo existe só nos perfis worker e seal.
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

    @DynamicPropertySource
    static void tsa(DynamicPropertyRegistry registry) {
      registerTsa(registry);
    }
  }

  @Nested
  @ActiveProfiles("seal")
  class Seal extends HealthCheck {
    Seal() {
      super("seal");
    }

    @DynamicPropertySource
    static void tsa(DynamicPropertyRegistry registry) {
      registerTsa(registry);
    }
  }

  /** Perfis em que a porta do carimbo do tempo existe. */
  private static final Set<String> WITH_TIMESTAMP_PORT = Set.of("worker", "seal");

  /**
   * Fora de local e teste, os perfis worker e seal só sobem com a TSA configurada: URL https
   * pública (um endereço de documentação, sem tráfego) e uma âncora em PEM gerada no teste.
   */
  static void registerTsa(DynamicPropertyRegistry registry) {
    registry.add("okei.tsa.production.url", () -> "https://203.0.113.10/tsa");
    registry.add("okei.tsa.production.trust-anchors", ProfilesHealthTest::anchorPem);
  }

  private static String anchorPem() {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      KeyPair keys = generator.generateKeyPair();
      X500Name name = new X500Name("CN=Ancora TESTE");
      Instant start = Instant.parse("2026-01-01T00:00:00Z");
      X509Certificate certificate =
          new JcaX509CertificateConverter()
              .getCertificate(
                  new JcaX509v3CertificateBuilder(
                          name,
                          BigInteger.ONE,
                          Date.from(start),
                          Date.from(start.plus(Duration.ofDays(3650))),
                          name,
                          keys.getPublic())
                      .build(
                          new JcaContentSignerBuilder("SHA256withRSA").build(keys.getPrivate())));
      Path file = Files.createTempFile("okei-anchor", ".pem");
      file.toFile().deleteOnExit();
      Files.writeString(
          file,
          "-----BEGIN CERTIFICATE-----\n"
              + Base64.getMimeEncoder().encodeToString(certificate.getEncoded())
              + "\n-----END CERTIFICATE-----\n");
      return "file:" + file.toAbsolutePath();
    } catch (Exception e) {
      throw new IllegalStateException(e);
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

    @Autowired private ApplicationContext context;

    HealthCheck(String profile) {
      this.profile = profile;
    }

    @Test
    void startsWithTheRoleProfile() {
      assertThat(environment.getActiveProfiles()).containsExactly(profile);
      assertThat(environment.getProperty("okei.role")).isEqualTo(profile);
    }

    @Test
    void springSecurityLoggersStayAtInfoOrAbove() {
      SecurityLoggerLevels.assertInfoOrAbove(profile);
    }

    @Test
    void timestampPortExistsOnlyInWorkerAndSeal() {
      assertThat(context.getBeanNamesForType(TimestampPort.class))
          .hasSize(WITH_TIMESTAMP_PORT.contains(profile) ? 1 : 0);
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
