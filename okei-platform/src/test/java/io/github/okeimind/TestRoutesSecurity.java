package io.github.okeimind;

import io.github.okeimind.api.security.ApiSecurityConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Cadeia só de teste para os controllers de teste do kernel e da varredura de log, em {@code
 * /test/**} e {@code /s/**}. Sem ela, a cadeia padrão responde 404 a essas rotas, como responde a
 * toda rota que nenhuma cadeia declarou. Não entra no jar.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestRoutesSecurity {

  @Bean
  @Order(2)
  SecurityFilterChain testRoutesSecurityFilterChain(HttpSecurity http) throws Exception {
    ApiSecurityConfiguration.minimal(http)
        .securityMatcher("/test/**", "/s/**")
        .authorizeHttpRequests(requests -> requests.anyRequest().permitAll());
    return http.build();
  }
}
