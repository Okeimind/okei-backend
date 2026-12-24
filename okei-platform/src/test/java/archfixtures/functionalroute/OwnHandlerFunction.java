package archfixtures.functionalroute;

import org.springframework.web.servlet.function.HandlerFunction;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

/** Isca: implementação própria do tratador de uma rota funcional. */
public class OwnHandlerFunction implements HandlerFunction<ServerResponse> {

  @Override
  public ServerResponse handle(ServerRequest request) {
    return ServerResponse.ok().build();
  }
}
