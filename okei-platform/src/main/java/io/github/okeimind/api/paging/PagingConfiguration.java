package io.github.okeimind.api.paging;

import io.github.okeimind.api.HmacKeys;
import java.util.List;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Monta o {@link Paging} com a chave do HMAC do cursor ({@link HmacKeys#CURSOR_KEY}) na subida e
 * liga a resolução do {@link PageRequest} nos controllers. A regra da chave, inclusive a recusa de
 * subida fora do modo local, está em {@link HmacKeys}. Também recusa a subida com duas listagens do
 * mesmo recurso ({@link ListingResources}). Existe só no perfil {@code api}, o único que registra a
 * {@code /v1}.
 */
@Configuration(proxyBeanMethods = false)
@Profile("api")
public class PagingConfiguration implements WebMvcConfigurer {

  private final Paging paging;

  public PagingConfiguration(Environment environment) {
    this.paging = new Paging(HmacKeys.resolve(environment, HmacKeys.CURSOR_KEY));
  }

  /** Depois de registradas as rotas, recusa a subida com dois {@link Listing} do mesmo recurso. */
  @Bean
  static SmartInitializingSingleton uniqueListingResources(ListableBeanFactory beans) {
    return () ->
        ListingResources.requireUnique(
            beans.getBeansOfType(RequestMappingHandlerMapping.class).values());
  }

  @Override
  public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
    resolvers.add(new PageRequestResolver(paging));
  }
}
