package archfixtures.functionalroute;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

/** Isca: rota funcional declarada como bean, sob a {@code /v1}. */
@Configuration(proxyBeanMethods = false)
public class FunctionalRoutes {

  @Bean
  RouterFunction<ServerResponse> functionalRoute() {
    return RouterFunctions.route()
        .POST(
            "/v1/test/functional", request -> ServerResponse.ok().body(request.body(String.class)))
        .build();
  }
}
