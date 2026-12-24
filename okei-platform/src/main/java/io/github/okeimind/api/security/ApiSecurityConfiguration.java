package io.github.okeimind.api.security;

import io.github.okeimind.api.ratelimit.AuthFailureLimiter;
import io.github.okeimind.api.ratelimit.CredentialRateLimiter;
import io.github.okeimind.iam.ApiKeyAuthenticator;
import jakarta.servlet.DispatcherType;
import org.apache.tomcat.util.buf.EncodedSolidusHandling;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring Security com a configuração mínima: duas cadeias, sem sessão, sem CSRF, sem form login,
 * sem HTTP Basic, sem logout, sem cache de requisição e sem anônimo.
 *
 * <ul>
 *   <li>Cadeia da API, {@code /v1/**}, só no perfil {@code api}: o filtro de chave antes do {@code
 *       AuthorizationFilter}, com o limite por credencial ({@link CredentialRateLimiter})
 *       consultado dentro da autenticação, toda rota autenticada, contexto de segurança só no
 *       atributo da requisição. 401 pelo ponto de entrada e 403 pelo tratador de acesso negado, no
 *       modelo de erro. Nos outros papéis a {@code /v1} cai na cadeia padrão e responde 404.
 *   <li>Cadeia padrão: libera só o {@code GET} da saúde do actuator e o despacho de erro do
 *       contêiner, e responde 404 no modelo de erro a todo o resto. Área nova do site declara a sua
 *       cadeia.
 * </ul>
 *
 * <p>O escopo de API é conferido por método, com
 * {@code @PreAuthorize("hasAuthority('SCOPE_...')")}; o {@code ArchitectureTest} recusa método de
 * controller em {@code /v1/**} sem a declaração. O firewall padrão ({@code StrictHttpFirewall})
 * fica ligado, e a requisição recusada por ele sai 400 no modelo de erro.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableMethodSecurity
public class ApiSecurityConfiguration {

  /** Caminhos da cadeia da API. */
  public static final String API_PATHS = "/v1/**";

  @Bean
  @Order(1)
  @Profile("api")
  SecurityFilterChain apiSecurityFilterChain(
      HttpSecurity http,
      ObjectProvider<ApiKeyAuthenticator> authenticator,
      CredentialRateLimiter limiter,
      AuthFailureLimiter failures,
      JsonMapper json)
      throws Exception {
    SecurityContextRepository contexts = new RequestAttributeSecurityContextRepository();
    var unauthorized = AccessErrorWriters.unauthorized(json);
    var forbidden = AccessErrorWriters.forbidden(json);
    ApiKeyAuthenticationFilter filter =
        new ApiKeyAuthenticationFilter(
            authenticator.getIfAvailable(),
            limiter,
            failures,
            unauthorized,
            forbidden,
            contexts,
            json);
    minimal(http)
        .securityMatcher(API_PATHS)
        .securityContext(context -> context.securityContextRepository(contexts))
        .authorizeHttpRequests(requests -> requests.anyRequest().authenticated())
        .exceptionHandling(exceptions ->
            exceptions.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
        .addFilterBefore(filter, AuthorizationFilter.class);
    return http.build();
  }

  @Bean
  @Order(Ordered.LOWEST_PRECEDENCE)
  SecurityFilterChain defaultSecurityFilterChain(HttpSecurity http, JsonMapper json)
      throws Exception {
    var notFound = AccessErrorWriters.notFound(json);
    minimal(http)
        .securityContext(context ->
            context.securityContextRepository(new RequestAttributeSecurityContextRepository()))
        .authorizeHttpRequests(requests ->
            requests
                .dispatcherTypeMatchers(DispatcherType.ERROR)
                .permitAll()
                .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**")
                .permitAll()
                .anyRequest()
                .denyAll())
        .exceptionHandling(exceptions ->
            exceptions.authenticationEntryPoint(notFound).accessDeniedHandler(notFound));
    return http.build();
  }

  /** 400 no modelo de erro para a requisição que o firewall recusa. */
  @Bean
  RequestRejectedHandler requestRejectedHandler(JsonMapper json) {
    return AccessErrorWriters.rejected(json);
  }

  /**
   * O Tomcat recusaria a barra codificada ({@code %2F}) com uma página HTML própria, antes da
   * aplicação. Com {@code passthrough} ela chega sem decodificar ao firewall do Spring Security,
   * que recusa a requisição com o 400 no modelo de erro. A barra invertida codificada ({@code %5C})
   * segue o mesmo caminho.
   */
  @Bean
  WebServerFactoryCustomizer<TomcatServletWebServerFactory> encodedSlashReachesTheFirewall() {
    return factory ->
        factory.addConnectorCustomizers(connector -> {
          connector.setEncodedSolidusHandling(EncodedSolidusHandling.PASS_THROUGH.getValue());
          connector.setEncodedReverseSolidusHandling(
              EncodedSolidusHandling.PASS_THROUGH.getValue());
        });
  }

  /** Desliga sessão, CSRF, form login, HTTP Basic, logout, cache de requisição e anônimo. */
  public static HttpSecurity minimal(HttpSecurity http) throws Exception {
    return http.sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .csrf(AbstractHttpConfigurer::disable)
        .formLogin(AbstractHttpConfigurer::disable)
        .httpBasic(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable)
        .requestCache(AbstractHttpConfigurer::disable)
        .anonymous(AbstractHttpConfigurer::disable);
  }
}
