package io.github.okeimind.api.limits;

import static org.assertj.core.api.Assertions.assertThat;

import archfixtures.registeredbody.api.BinaryVariantsController;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;
import org.springframework.web.context.support.StaticWebApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Conferência da lista de operações binárias com rotas que o papel {@code api} recusaria na subida:
 * duas no mesmo método e caminho, e uma sem método HTTP. O mapeamento é montado sem o contexto da
 * aplicação.
 */
class BinaryUploadRoutesTest {

  private static final List<String> PDF = List.of("application/pdf");
  private static final String TWIN = "/v1/test/binary-variants/{id}/twin";
  private static final String EVERY_METHOD = "/v1/test/binary-variants/{id}/every-method";

  private static List<RequestMappingHandlerMapping> mappings;

  @BeforeAll
  static void registerTheRoutes() {
    StaticWebApplicationContext context = new StaticWebApplicationContext();
    context.registerSingleton("variants", BinaryVariantsController.class);
    context.refresh();
    RequestMappingHandlerMapping mapping = new RequestMappingHandlerMapping();
    mapping.setApplicationContext(context);
    mapping.afterPropertiesSet();
    mappings = List.of(mapping);
  }

  @Test
  void itemWithTwoRoutesIsRejected() {
    assertThat(BinaryUploadRoutes.conflicts(uploads("POST", TWIN), mappings))
        .contains("listed upload matches 2 registered routes with a BinaryBody: POST " + TWIN);
  }

  /** A rota sem método aceita todos, e nenhum item da lista a cobre. */
  @Test
  void routeWithoutAnHttpMethodIsOutsideEveryList() {
    assertThat(BinaryUploadRoutes.binaryRoutes(mappings)).contains("* " + EVERY_METHOD);
    assertThat(BinaryUploadRoutes.conflicts(uploads("POST", EVERY_METHOD), mappings))
        .contains(
            "route with a BinaryBody outside the list: * " + EVERY_METHOD,
            "listed upload matches 0 registered routes with a BinaryBody: POST " + EVERY_METHOD);
  }

  private static BinaryUploads uploads(String method, String path) {
    return new BinaryUploads(List.of(new BinaryUpload(method, path, DataSize.ofMegabytes(1), PDF)));
  }
}
