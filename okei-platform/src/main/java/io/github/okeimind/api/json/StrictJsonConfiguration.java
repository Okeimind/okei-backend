package io.github.okeimind.api.json;

import io.github.okeimind.api.ApiLimits;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.http.converter.autoconfigure.ServerHttpMessageConvertersCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import tools.jackson.databind.json.JsonMapper;

/**
 * Troca o conversor JSON das requisições HTTP por um com leitura estrita, montado a partir do
 * {@code JsonMapper} do Spring, com o teto de corpo e o de campos da propriedade {@code okei.api}.
 * O customizador roda por último, depois do que o Spring Boot registra, e o conversor dele é o que
 * vale. O {@code JsonMapper} do contexto continua o mesmo.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ApiLimits.class)
public class StrictJsonConfiguration {

  @Bean
  StrictJson strictJson(JsonMapper json, ApiLimits limits) {
    return StrictJson.of(json, limits.maxRequestBody().toBytes(), limits.maxErrorFields());
  }

  @Bean
  @Order(Ordered.LOWEST_PRECEDENCE)
  ServerHttpMessageConvertersCustomizer strictJsonRequestBodies(StrictJson strict) {
    StrictJsonHttpMessageConverter converter = new StrictJsonHttpMessageConverter(strict);
    return builder -> builder.withJsonConverter(converter);
  }
}
