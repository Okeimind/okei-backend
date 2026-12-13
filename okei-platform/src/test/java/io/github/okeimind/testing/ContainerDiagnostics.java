package io.github.okeimind.testing;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Monta o diagnóstico de um contêiner que não subiu no prazo, para separar Docker disputado de
 * defeito do teste: estado do contêiner, prazo e tempo esperado, quantidade de contêineres em
 * execução no daemon e as últimas {@value #LOG_LINES} linhas do log.
 *
 * <p>O log passa por duas trocas antes de sair. O valor de toda variável de ambiente do contêiner
 * cujo nome contém {@code PASSWORD}, {@code SECRET}, {@code ACCESS_KEY} ou {@code TOKEN} vira
 * {@value #REDACTED} onde quer que apareça no texto. Depois, em todo par {@code NOME=valor} ou
 * {@code NOME: valor} com um desses termos no nome, o valor vira {@value #REDACTED}.
 */
public final class ContainerDiagnostics {

  static final int LOG_LINES = 50;
  static final String REDACTED = "[redacted]";

  /** Valor com menos caracteres que isso não é trocado no texto, para não embaralhar o log. */
  private static final int MIN_LITERAL_LENGTH = 4;

  private static final Pattern SENSITIVE_NAME =
      Pattern.compile("PASSWORD|SECRET|ACCESS_?KEY|TOKEN", Pattern.CASE_INSENSITIVE);

  private static final Pattern SENSITIVE_PAIR =
      Pattern.compile(
          "([\\w.-]*(?:PASSWORD|SECRET|ACCESS_?KEY|TOKEN)[\\w.-]*[\"']?\\s*[=:]\\s*)"
              + "(\"[^\"]*\"|'[^']*'|[^\\s,;&\"']+)",
          Pattern.CASE_INSENSITIVE);

  private ContainerDiagnostics() {}

  /** Diagnóstico de subida, com os valores sensíveis do log trocados por marcador. */
  public static String describe(
      String image,
      String state,
      Duration timeout,
      Duration waited,
      int runningContainers,
      Map<String, String> environment,
      String logs) {
    String running = runningContainers < 0 ? "unavailable" : Integer.toString(runningContainers);
    return """
    Container %s did not become ready within the startup timeout of %s (waited %s).
    The timeout comes from %s or %s.
    Container state: %s.
    Running containers on the Docker daemon: %s.
    Last %d log lines, with sensitive values replaced by %s:
    %s\
    """
        .formatted(
            image,
            timeout,
            waited,
            ContainerStartup.PROPERTY,
            ContainerStartup.ENVIRONMENT,
            state,
            running,
            LOG_LINES,
            REDACTED,
            lastLines(redact(logs, environment)));
  }

  /** Troca os valores sensíveis do log por {@value #REDACTED}. */
  static String redact(String logs, Map<String, String> environment) {
    String redacted = logs;
    List<String> secrets =
        environment.entrySet().stream()
            .filter(entry -> SENSITIVE_NAME.matcher(entry.getKey()).find())
            .map(Map.Entry::getValue)
            .filter(value -> value != null && value.length() >= MIN_LITERAL_LENGTH)
            .sorted(Comparator.comparingInt(String::length).reversed())
            .toList();
    for (String secret : secrets) {
      redacted = redacted.replace(secret, REDACTED);
    }
    return SENSITIVE_PAIR
        .matcher(redacted)
        .replaceAll(match -> Matcher.quoteReplacement(match.group(1) + REDACTED));
  }

  private static String lastLines(String logs) {
    List<String> lines = logs.lines().toList();
    List<String> tail = lines.subList(Math.max(0, lines.size() - LOG_LINES), lines.size());
    return tail.isEmpty() ? "(no log output)" : String.join("\n", tail);
  }
}
