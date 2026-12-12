package io.github.okeimind.shared;

import jakarta.servlet.DispatcherType;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.TimeZone;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Beans do kernel: o {@link Clock} único do servidor, o gerador de UUIDv7, a serialização de datas
 * em UTC e o filtro de request id.
 *
 * <p>Este é o único lugar do código de produção que cria um relógio do sistema. Todo o resto recebe
 * o {@link Clock} por injeção; o {@code ArchitectureTest} confere.
 */
@Configuration(proxyBeanMethods = false)
public class SharedConfiguration {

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
