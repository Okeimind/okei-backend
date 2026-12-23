package io.github.okeimind.api.limits;

import io.github.okeimind.api.ApiLimits;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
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

  @Bean
  FilterRegistrationBean<RequestBodyLimitFilter> requestBodyLimitFilter(
      ApiLimits limits, JsonMapper json) {
    FilterRegistrationBean<RequestBodyLimitFilter> registration =
        new FilterRegistrationBean<>(
            new RequestBodyLimitFilter(limits.maxRequestBody().toBytes(), json));
    registration.addUrlPatterns("/v1/*");
    registration.setOrder(ORDER);
    registration.setDispatcherTypes(DispatcherType.REQUEST);
    return registration;
  }
}
