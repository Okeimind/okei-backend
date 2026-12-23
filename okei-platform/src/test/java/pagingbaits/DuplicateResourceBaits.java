package pagingbaits;

import io.github.okeimind.api.paging.Listing;
import io.github.okeimind.api.paging.Page;
import io.github.okeimind.api.paging.PageRequest;
import java.util.List;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Isca: duas listagens de controllers diferentes declaram o mesmo recurso. */
@TestConfiguration(proxyBeanMethods = false)
@Import({DuplicateResourceBaits.First.class, DuplicateResourceBaits.Second.class})
public class DuplicateResourceBaits {

  /** Primeira listagem do recurso {@code deliveries}. */
  @RestController
  public static class First {
    @GetMapping("/v1/test/bait/first")
    public Page<String> list(@Listing(resource = "deliveries") PageRequest page) {
      return new Page<>(List.of(), null);
    }
  }

  /** Segunda listagem do mesmo recurso, em outro caminho. */
  @RestController
  public static class Second {
    @GetMapping("/v1/test/bait/{parent}/second")
    public Page<String> list(@Listing(resource = "deliveries") PageRequest page) {
      return new Page<>(List.of(), null);
    }
  }
}
