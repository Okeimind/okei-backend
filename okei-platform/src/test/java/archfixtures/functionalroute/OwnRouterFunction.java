package archfixtures.functionalroute;

import java.util.Optional;
import org.springframework.web.servlet.function.HandlerFunction;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

/** Isca: implementação própria da rota funcional. */
public class OwnRouterFunction implements RouterFunction<ServerResponse> {

  @Override
  public Optional<HandlerFunction<ServerResponse>> route(ServerRequest request) {
    return Optional.empty();
  }
}
