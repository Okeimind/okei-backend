package io.github.okeimind.testing;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Monta o diagnóstico de um contêiner que não subiu no prazo, para separar Docker disputado de
 * defeito do teste: estado do contêiner, prazo e tempo esperado, quantidade de contêineres em
 * execução no daemon e as últimas {@value #LOG_LINES} linhas do log.
 *
 * <p>O log passa por duas trocas antes de sair. Primeiro, o valor de toda variável de ambiente do
 * contêiner cujo nome contém {@code PASSWORD}, {@code PASSWD}, {@code SECRET}, {@code ACCESS_KEY},
 * {@code TOKEN} ou {@code SENHA} vira {@value #REDACTED} onde quer que apareça no texto, também em
 * maiúsculas ou minúsculas, em Base64 (padrão e URL, com e sem preenchimento), em hexadecimal, com
 * barra invertida antes das aspas ou da própria barra e codificado em URL. Valor com menos de
 * {@value #MIN_LITERAL_LENGTH} caracteres fica fora dessa troca. Depois, o valor vira {@value
 * #REDACTED} em todo par com um desses termos no nome: {@code NOME=valor}, {@code NOME: valor},
 * {@code NOME valor} com espaços ou tabulação, {@code "NOME": "valor"} em JSON, a opção de linha de
 * comando {@code --nome valor} e a opção {@code -p valor}.
 */
public final class ContainerDiagnostics {

  static final int LOG_LINES = 50;
  static final String REDACTED = "[redacted]";

  /** Valor com menos caracteres que isso não é trocado no texto, para não embaralhar o log. */
  static final int MIN_LITERAL_LENGTH = 6;

  private static final String TERMS = "PASSWORD|PASSWD|SECRET|ACCESS_?KEY|TOKEN|SENHA";

  private static final Pattern SENSITIVE_NAME = Pattern.compile(TERMS, Pattern.CASE_INSENSITIVE);

  /**
   * Nome inteiro com um dos termos. Começa só no início de uma palavra e a consome sem voltar, para
   * que a busca fique linear no tamanho do log.
   */
  private static final String NAME = "(?<![\\w.-])(?=[\\w.-]*?(?:" + TERMS + "))[\\w.-]++";

  /** {@code NOME=valor}, {@code NOME: valor} e {@code --nome=valor}. */
  private static final String ASSIGNED = NAME + "\\s*+[=:]\\s*+";

  /** {@code "NOME": "valor"} e {@code 'NOME': 'valor'}, com ou sem espaço nos dois-pontos. */
  private static final String JSON = "[\"']" + NAME + "[\"']\\s*+:\\s*+";

  /** {@code NOME valor}, {@code NOME valor} e {@code --nome valor}. */
  private static final String SPACED = NAME + "[ \\t]++";

  /** Opção curta de senha de linha de comando, {@code -p valor}. */
  private static final String SHORT_PASSWORD_OPTION = "(?<![\\w.-])-p[ \\t]++";

  /** Valor entre aspas duplas (com escapes), entre aspas simples ou solto até o separador. */
  private static final String VALUE = "(\"(?:[^\"\\\\]|\\\\.)*+\"|'[^']*+'|[^\\s,;&\"']++)";

  private static final Pattern SENSITIVE_PAIR =
      Pattern.compile(
          "(" + String.join("|", ASSIGNED, JSON, SPACED, SHORT_PASSWORD_OPTION) + ")" + VALUE,
          Pattern.CASE_INSENSITIVE);

  /** Combinações de barra invertida, aspas duplas e aspas simples que o log pode escapar. */
  private static final List<String> ESCAPED_CHARACTERS =
      List.of("\\", "\"", "'", "\\\"", "\\'", "\"'", "\\\"'");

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
    List<Pattern> forms =
        environment.entrySet().stream()
            .filter(entry -> SENSITIVE_NAME.matcher(entry.getKey()).find())
            .map(Map.Entry::getValue)
            .filter(value -> value != null && value.length() >= MIN_LITERAL_LENGTH)
            .flatMap(value -> formsOf(value).stream())
            .distinct()
            .sorted(Comparator.comparingInt((Pattern form) -> form.pattern().length()).reversed())
            .toList();
    for (Pattern form : forms) {
      redacted = form.matcher(redacted).replaceAll(REDACTED);
    }
    return SENSITIVE_PAIR
        .matcher(redacted)
        .replaceAll(match -> Matcher.quoteReplacement(match.group(1) + REDACTED));
  }

  /**
   * Formas em que o valor pode aparecer no log. O valor, o hexadecimal, as formas com escape e a
   * codificada em URL são comparadas sem diferença entre maiúsculas e minúsculas; o Base64, exato.
   */
  private static List<Pattern> formsOf(String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    Set<String> anyCase = new LinkedHashSet<>();
    anyCase.add(value);
    anyCase.add(HexFormat.of().formatHex(bytes));
    anyCase.add(URLEncoder.encode(value, StandardCharsets.UTF_8));
    anyCase.add(URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20"));
    for (String characters : ESCAPED_CHARACTERS) {
      anyCase.add(escaped(value, characters));
    }
    Set<String> exact = new LinkedHashSet<>();
    exact.add(Base64.getEncoder().encodeToString(bytes));
    exact.add(Base64.getEncoder().withoutPadding().encodeToString(bytes));
    exact.add(Base64.getUrlEncoder().encodeToString(bytes));
    exact.add(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
    List<Pattern> forms = new ArrayList<>();
    anyCase.forEach(form ->
        forms.add(
            Pattern.compile(Pattern.quote(form), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)));
    exact.forEach(form -> forms.add(Pattern.compile(Pattern.quote(form))));
    return forms;
  }

  /** O valor com barra invertida antes de cada caractere de {@code characters}. */
  private static String escaped(String value, String characters) {
    StringBuilder escaped = new StringBuilder(value.length() + 8);
    for (char c : value.toCharArray()) {
      if (characters.indexOf(c) >= 0) {
        escaped.append('\\');
      }
      escaped.append(c);
    }
    return escaped.toString();
  }

  private static String lastLines(String logs) {
    List<String> lines = logs.lines().toList();
    List<String> tail = lines.subList(Math.max(0, lines.size() - LOG_LINES), lines.size());
    return tail.isEmpty() ? "(no log output)" : String.join("\n", tail);
  }
}
