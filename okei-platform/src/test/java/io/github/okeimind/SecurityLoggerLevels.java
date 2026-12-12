package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import java.util.List;
import org.slf4j.LoggerFactory;

/**
 * Nível efetivo dos loggers do Spring Security na aplicação que está de pé. Em {@code DEBUG} eles
 * registram o caminho e a query string de cada requisição, por onde uma chave de API pode chegar.
 */
public final class SecurityLoggerLevels {

  /** O logger raiz do Spring Security e os que registram a requisição em {@code DEBUG}. */
  static final List<String> LOGGERS =
      List.of(
          "org.springframework.security",
          "org.springframework.security.web.FilterChainProxy",
          "org.springframework.security.web.access",
          "org.springframework.security.web.authentication",
          "org.springframework.security.web.firewall",
          "org.springframework.security.web.context",
          "org.springframework.security.authorization");

  private SecurityLoggerLevels() {}

  /** Confere que cada logger do Spring Security está em {@code INFO} ou acima. */
  public static void assertInfoOrAbove(String profile) {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    for (String name : LOGGERS) {
      Level level = context.getLogger(name).getEffectiveLevel();
      assertThat(level.isGreaterOrEqual(Level.INFO))
          .as("logger %s in profile %s is at %s", name, profile, level)
          .isTrue();
    }
  }
}
