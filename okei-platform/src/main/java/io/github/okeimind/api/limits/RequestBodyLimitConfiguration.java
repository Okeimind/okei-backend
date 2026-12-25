package io.github.okeimind.api.limits;

import io.github.okeimind.api.ApiLimits;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletContext;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping;
import tools.jackson.databind.json.JsonMapper;

/**
 * Registra o {@link RequestBodyLimitFilter} na {@code /v1}, logo depois do filtro de request id
 * (que tem a maior precedência) e antes da cadeia do Spring Security, com o teto de {@code
 * okei.api.max-request-body}. Existe só no perfil {@code api}, o único que registra a {@code /v1};
 * nos outros, um {@code POST /v1/...} grande cai na cadeia padrão e responde 404.
 */
@Configuration(proxyBeanMethods = false)
@Profile("api")
@EnableConfigurationProperties(ApiLimits.class)
public class RequestBodyLimitConfiguration {

  /** Ordem do filtro: depois do filtro de request id, antes de qualquer outro. */
  public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 20;

  /** Lista única das operações binárias, lida pelo filtro e pela conferência das rotas. */
  @Bean
  BinaryUploads binaryUploads() {
    return new BinaryUploads(RequestBodyLimitFilter.BINARY_UPLOADS);
  }

  /** Recusa a subida quando a lista e as rotas registradas não batem. */
  @Bean
  BinaryUploadRoutes binaryUploadRoutes(
      BinaryUploads uploads, ObjectProvider<RequestMappingInfoHandlerMapping> mappings) {
    return new BinaryUploadRoutes(uploads, mappings);
  }

  /** Recusa a subida quando outro mapeamento, que não o dos controllers, atende a {@code /v1}. */
  @Bean
  ControllerRoutesOnly controllerRoutesOnly(ListableBeanFactory beans) {
    return new ControllerRoutesOnly(beans);
  }

  /** Recusa a subida quando outro servlet, que não o da aplicação, atende a {@code /v1}. */
  @Bean
  DispatcherServletOnly dispatcherServletOnly(ObjectProvider<ServletContext> context) {
    return new DispatcherServletOnly(context);
  }

  /** Recusa o corpo em operação que não o declara. */
  @Bean
  WebMvcConfigurer undeclaredBodyInterceptor(JsonMapper json) {
    return new WebMvcConfigurer() {
      @Override
      public void addInterceptors(InterceptorRegistry registry) {
        registry
            .addInterceptor(new UndeclaredBodyInterceptor(json))
            .addPathPatterns("/v1/**")
            .order(Ordered.HIGHEST_PRECEDENCE);
      }
    };
  }

  @Bean
  FilterRegistrationBean<RequestBodyLimitFilter> requestBodyLimitFilter(
      ApiLimits limits, JsonMapper json, BinaryUploads uploads) {
    FilterRegistrationBean<RequestBodyLimitFilter> registration =
        new FilterRegistrationBean<>(
            new RequestBodyLimitFilter(limits.maxRequestBody().toBytes(), json, uploads));
    registration.addUrlPatterns("/v1/*");
    registration.setOrder(ORDER);
    registration.setDispatcherTypes(DispatcherType.REQUEST);
    return registration;
  }
}
