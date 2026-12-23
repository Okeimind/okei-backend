package archfixtures.idempotentpost.api;

import io.github.okeimind.idempotency.Idempotent;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;

/** Rotas por {@code HttpExchange}, que o Spring MVC registra no servidor. */
@RestController
@RequestMapping("/v1/exchanges")
public class ExchangeController {

  /** Isca: {@code POST} por {@code PostExchange}. */
  @PostExchange("/run")
  public String run() {
    return "";
  }

  /** Isca: {@code HttpExchange} sem método aceita {@code POST}. */
  @HttpExchange("/any")
  public String any() {
    return "";
  }

  @PostExchange
  @Idempotent(resource = "exchange")
  public String create() {
    return "";
  }

  @GetExchange("/{id}")
  public String read() {
    return "";
  }
}
