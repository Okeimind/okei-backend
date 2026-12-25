package io.github.okeimind.api.paging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.pdf.gate.TestPdfGate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.AnnotationConfigUtils;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import pagingbaits.DuplicateResourceBaits;

/**
 * O recurso de cada listagem é único no contexto, porque ele entra na ligação do cursor: duas
 * listagens com o mesmo recurso aceitariam o cursor uma da outra. A aplicação com as duas listagens
 * de {@link DuplicateResourceBaits} não sobe; as listagens de teste da paginação, com recursos
 * distintos, passam.
 */
class ListingResourcesTest {

  @Test
  void twoListingsWithTheSameResourceAreRefused() {
    assertThatThrownBy(() ->
            ListingResources.requireUnique(
                List.of(
                    mapping(
                        DuplicateResourceBaits.First.class, DuplicateResourceBaits.Second.class))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("declare the same resource deliveries")
        .hasMessageContaining("DuplicateResourceBaits$First.list")
        .hasMessageContaining("DuplicateResourceBaits$Second.list");
  }

  @Test
  void listingsWithDistinctResourcesPass() {
    assertThatCode(() ->
            ListingResources.requireUnique(
                List.of(
                    mapping(DuplicateResourceBaits.First.class),
                    mapping(PagingTestController.class))))
        .doesNotThrowAnyException();
  }

  @Test
  void theSameHandlerMappedTwiceCountsOnce() {
    RequestMappingHandlerMapping mapping = mapping(DuplicateResourceBaits.First.class);

    assertThatCode(() -> ListingResources.requireUnique(List.of(mapping, mapping)))
        .doesNotThrowAnyException();
  }

  @Test
  void applicationWithTwoListingsOfTheSameResourceDoesNotStart() {
    SpringApplicationBuilder application =
        new SpringApplicationBuilder(OkeiApplication.class, DuplicateResourceBaits.class)
            .properties(
                TestEnvironments.OUTSIDE_LOCAL_MODE,
                HmacKeys.CURSOR_KEY + "=" + TestCursorKeys.generated(),
                HmacKeys.BUCKET_KEY + "=" + TestCursorKeys.generated(),
                "server.port=0",
                "server.address=127.0.0.1")
            .properties(TestPdfGate.properties())
            .properties(KeystoreTestSupport.UNUSED_KEYSTORE)
            .initializers(KeystoreTestSupport.inMemoryKms())
            .profiles("api")
            .web(WebApplicationType.SERVLET);

    Throwable failure = catchThrowable(() -> application.run().close());

    assertThat(NestedExceptionUtils.getMostSpecificCause(failure))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("declare the same resource deliveries");
  }

  /** Mapeamento do Spring MVC só com os controllers dados. */
  private static RequestMappingHandlerMapping mapping(Class<?>... controllers) {
    GenericWebApplicationContext context = new GenericWebApplicationContext();
    AnnotationConfigUtils.registerAnnotationConfigProcessors(context);
    MemoryRows rows = new MemoryRows();
    context.registerBean(MemoryRows.class, () -> rows);
    for (Class<?> controller : controllers) {
      context.registerBean(controller);
    }
    context.refresh();
    RequestMappingHandlerMapping mapping = new RequestMappingHandlerMapping();
    mapping.setApplicationContext(context);
    mapping.afterPropertiesSet();
    return mapping;
  }
}
