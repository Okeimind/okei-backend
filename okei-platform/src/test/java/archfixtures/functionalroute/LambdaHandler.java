package archfixtures.functionalroute;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.HttpRequestHandler;

/** Isca: o mesmo tratador por bean, escrito como lambda e sem classe que o implemente. */
@Configuration(proxyBeanMethods = false)
public class LambdaHandler {

  @Bean("/v1/test/lambda")
  HttpRequestHandler lambdaHandler() {
    return (request, response) -> response.setStatus(204);
  }
}
