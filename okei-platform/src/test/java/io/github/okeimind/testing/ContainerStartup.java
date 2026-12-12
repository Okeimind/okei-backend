package io.github.okeimind.testing;

import java.time.Duration;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.WaitStrategy;

/**
 * Prazo único de subida dos contêineres dos testes de integração.
 *
 * <p>O prazo vem da propriedade de sistema {@value #PROPERTY} ou, sem ela, da variável de ambiente
 * {@value #ENVIRONMENT}, em ISO-8601 ({@code PT5M}) ou em segundos ({@code 300}). Sem nenhuma das
 * duas, vale {@link #DEFAULT_TIMEOUT}. Zero, negativo ou texto que não é duração impede o teste de
 * começar.
 *
 * <p>Quando o contêiner não sobe no prazo, a falha traz o diagnóstico do {@link
 * ContainerDiagnostics}: estado do contêiner, tempo esperado, contêineres em execução no daemon e o
 * fim do log, com os valores sensíveis trocados por marcador.
 */
public final class ContainerStartup {

  public static final String PROPERTY = "okei.test.container-startup-timeout";
  public static final String ENVIRONMENT = "OKEI_TEST_CONTAINER_STARTUP_TIMEOUT";
  public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);

  private static final Pattern SECONDS = Pattern.compile("-?\\d+");

  private ContainerStartup() {}

  /** Prazo lido da propriedade de sistema ou da variável de ambiente, ou o padrão. */
  public static Duration timeout() {
    return timeout(System.getProperty(PROPERTY), System.getenv(ENVIRONMENT));
  }

  /**
   * Prazo de subida: a propriedade vence a variável de ambiente, e valor vazio conta como ausente.
   * A mensagem de erro cita o nome da propriedade e da variável, nunca o valor recebido.
   */
  public static Duration timeout(@Nullable String property, @Nullable String environment) {
    String value = property != null && !property.isBlank() ? property : environment;
    if (value == null || value.isBlank()) {
      return DEFAULT_TIMEOUT;
    }
    Duration timeout = parse(value.strip());
    if (timeout.isZero() || timeout.isNegative()) {
      throw invalid();
    }
    return timeout;
  }

  /**
   * Põe a estratégia de espera no contêiner com o prazo único e o diagnóstico de falha de subida.
   */
  public static <T extends GenericContainer<?>> T waitingFor(T container, WaitStrategy strategy) {
    container.waitingFor(new DiagnosingWaitStrategy(strategy).withStartupTimeout(timeout()));
    return container;
  }

  private static Duration parse(String value) {
    if (SECONDS.matcher(value).matches()) {
      try {
        return Duration.ofSeconds(Long.parseLong(value));
      } catch (NumberFormatException e) {
        throw invalid();
      }
    }
    try {
      return Duration.parse(value);
    } catch (RuntimeException e) {
      throw invalid();
    }
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException(
        PROPERTY
            + " (or the environment variable "
            + ENVIRONMENT
            + ") must be a positive duration in ISO-8601, such as PT5M, or in seconds");
  }
}
