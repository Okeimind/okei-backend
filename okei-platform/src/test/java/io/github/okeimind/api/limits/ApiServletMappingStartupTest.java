package io.github.okeimind.api.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import archfixtures.servlet.RegisteredServlet;
import archfixtures.servlet.SecondDispatcher;
import io.github.okeimind.OkeiApplication;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.shared.TestEnvironments;
import jakarta.servlet.http.HttpServlet;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.web.context.WebApplicationContext;

/**
 * Na subida do papel {@code api}, pelo Tomcat real, só o {@code DispatcherServlet} da aplicação
 * atende a {@code /v1}; outro servlet que a alcance impede a subida.
 */
class ApiServletMappingStartupTest {

  @Test
  void theApiRoleStartsWithTheServletOfTheFramework() {
    try (ConfigurableApplicationContext context = start()) {
      assertThat(((WebApplicationContext) context).getServletContext().getServletRegistrations())
          .containsOnlyKeys("dispatcherServlet");
      assertThat(context.getBeansOfType(DispatcherServletOnly.class)).hasSize(1);
    }
  }

  @Test
  void anotherServletUnderTheApiStopsTheStartWithoutItsPath() {
    assertRefused("probeServlet", RegisteredServlet.class);
    assertRefused("secondDispatcher", SecondDispatcher.class);
  }

  /** O mapeamento que cobre a {@code /v1} sem citá-la também é recusado. */
  @ParameterizedTest
  @CsvSource({
    "/v1, true",
    "/v1/files/*, true",
    "/*, true",
    "/, true",
    "*.json, true",
    "/pages/*, false",
    "/v10/*, false"
  })
  void onlyAMappingAwayFromTheApiPasses(String mapping, boolean refused) {
    SpringApplicationBuilder application = application();
    application.application().addInitializers(context -> registerProbe(context, mapping));

    if (refused) {
      assertThatThrownBy(() -> application.run().close()).hasMessage(message("probeServlet"));
    } else {
      try (ConfigurableApplicationContext context = application.run()) {
        assertThat(context.isRunning()).isTrue();
      }
    }
  }

  private static void registerProbe(ConfigurableApplicationContext context, String mapping) {
    ServletRegistrationBean<HttpServlet> probe =
        new ServletRegistrationBean<>(new HttpServlet() {}, mapping);
    probe.setName("probeServlet");
    // Antes do DispatcherServlet: no mesmo caminho, o Tomcat fica com o primeiro registro.
    probe.setOrder(Ordered.HIGHEST_PRECEDENCE);
    context.getBeanFactory().registerSingleton("probe", probe);
  }

  private static void assertRefused(String servlet, Class<?> bait) {
    assertThatThrownBy(() -> start(bait).close())
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(message(servlet));
  }

  private static String message(String servlet) {
    return "Refusing to start: only the DispatcherServlet of the application serves the /v1, and"
        + " these servlets may reach it: "
        + servlet;
  }

  private static ConfigurableApplicationContext start(Class<?>... extra) {
    return application(extra).run();
  }

  private static SpringApplicationBuilder application(Class<?>... extra) {
    Class<?>[] sources = Arrays.copyOf(extra, extra.length + 1);
    sources[extra.length] = OkeiApplication.class;
    return new SpringApplicationBuilder(sources)
        .properties(
            TestEnvironments.OUTSIDE_LOCAL_MODE, "server.port=0", TestEnvironments.LOOPBACK_ONLY)
        .initializers(new ApiRole.Initializer())
        .profiles("api");
  }
}
