package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.pdf.gate.TestPdfGate;
import java.util.Arrays;
import org.apache.catalina.Valve;
import org.apache.catalina.valves.RemoteIpValve;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.filter.ForwardedHeaderFilter;

/**
 * O servidor não troca o endereço da conexão pelo de um cabeçalho, nem na plataforma em que o
 * Spring Boot ligaria a válvula do Tomcat sozinho, com a lista de proxies internos dela.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {
      TestEnvironments.OUTSIDE_LOCAL_MODE,
      TestEnvironments.LOOPBACK_ONLY,
      "spring.main.cloud-platform=kubernetes"
    })
@ActiveProfiles("validator")
class RemoteAddressConfigTest {

  @DynamicPropertySource
  static void pdfGate(DynamicPropertyRegistry registry) {
    TestPdfGate.register((name, value) -> registry.add(name, () -> value));
  }

  @Autowired private ServletWebServerApplicationContext context;

  @Test
  void noForwardedHeaderHandlingIsInstalled() {
    TomcatWebServer server = (TomcatWebServer) context.getWebServer();
    Valve[] valves = server.getTomcat().getEngine().getPipeline().getValves();

    assertThat(valves).isNotEmpty();
    assertThat(Arrays.stream(valves).anyMatch(RemoteIpValve.class::isInstance)).isFalse();
    assertThat(context.getBeanNamesForType(ForwardedHeaderFilter.class)).isEmpty();
  }
}
