package archfixtures.fieldreasons.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Isca: {@code @Digits}, fora da tabela, no item de uma lista do corpo. */
@RestController
public class AmountController {

  public record Order(List<@Valid Line> lines) {}

  public record Line(@Digits(integer = 3, fraction = 2) BigDecimal amount) {}

  @PostMapping("/v1/orders")
  public String create(@Valid @RequestBody Order order) {
    return "";
  }
}
