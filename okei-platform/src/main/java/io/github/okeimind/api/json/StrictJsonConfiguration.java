package io.github.okeimind.api.json;

import org.springframework.boot.http.converter.autoconfigure.ServerHttpMessageConvertersCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Troca o conversor JSON das requisições HTTP por um com leitura estrita, montado a partir do
 * {@code JsonMapper} do Spring. O customizador roda por último, depois do que o Spring Boot
 * registra, e o conversor dele é o que vale. O {@code JsonMapper} do contexto continua o mesmo.
 */
@Configuration(proxyBeanMethods = false)
public class StrictJsonConfiguration {

  @Bean
  @Order(Ordered.LOWEST_PRECEDENCE)
  ServerHttpMessageConvertersCustomizer strictJsonRequestBodies(JsonMapper json) {
    JacksonJsonHttpMessageConverter converter =
        new JacksonJsonHttpMessageConverter(StrictJson.mapper(json));
    return builder -> builder.withJsonConverter(converter);
  }
}
