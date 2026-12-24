package archfixtures.functionalroute;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

/** Isca: rota funcional fora da {@code /v1}, também recusada. */
@Configuration(proxyBeanMethods = false)
public class OtherFunctionalRoutes {

  @Bean
  RouterFunction<ServerResponse> pageRoute() {
    return RouterFunctions.route().GET("/page", request -> ServerResponse.ok().build()).build();
  }
}
