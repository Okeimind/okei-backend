package io.github.okeimind.shared;

import io.github.okeimind.shared.outbound.LoopbackReleaseGuard;
import jakarta.servlet.DispatcherType;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.TimeZone;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.boot.tomcat.ConfigurableTomcatWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Beans do kernel: o {@link Clock} único do servidor, o gerador de UUIDv7, a serialização de datas
 * em UTC, a válvula e o filtro de request id e os verificadores que recusam, na subida, adaptador
 * local e liberação do loopback fora dos ambientes local e de teste.
 *
 * <p>Este é o único lugar do código de produção que cria um relógio do sistema. Todo o resto recebe
 * o {@link Clock} por injeção; o {@code ArchitectureTest} confere.
 */
@Configuration(proxyBeanMethods = false)
public class SharedConfiguration {

  /** Estático porque é {@code BeanFactoryPostProcessor} e roda antes dos outros beans. */
  @Bean
  public static LocalEnvironmentGuard localEnvironmentGuard() {
    return new LocalEnvironmentGuard();
  }

  /** Vale em todo papel, também nos que não têm cliente de saída. */
  @Bean
  public static LoopbackReleaseGuard loopbackReleaseGuard() {
    return new LoopbackReleaseGuard();
  }

  @Bean
  public Clock clock() {
    return Clock.systemUTC();
  }

  @Bean
  public UuidV7Generator uuidV7Generator(Clock clock) {
    return new UuidV7Generator(clock);
  }

  @Bean
  public JsonMapperBuilderCustomizer utcDateTimeCustomizer() {
    return builder ->
        builder
            .addModule(new UtcDateTimeModule())
            .defaultTimeZone(TimeZone.getTimeZone(ZoneOffset.UTC));
  }

  /**
   * A válvula fica no motor do Tomcat, fora da cadeia de filtros, para que a linha que o Tomcat
   * escreve sobre a exceção de um filtro também leve o request id.
   */
  @Bean
  public WebServerFactoryCustomizer<ConfigurableTomcatWebServerFactory> requestIdValve(
      UuidV7Generator ids) {
    return factory -> factory.addEngineValves(new RequestIdValve(ids));
  }

  @Bean
  public FilterRegistrationBean<RequestIdFilter> requestIdFilter(UuidV7Generator ids) {
    FilterRegistrationBean<RequestIdFilter> registration =
        new FilterRegistrationBean<>(new RequestIdFilter(ids));
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
    registration.setDispatcherTypes(
        DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
    return registration;
  }
}
