package io.github.okeimind.ops.logging;

import io.github.okeimind.shared.RequestId;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/**
 * Nomes dos campos do log JSON e a allowlist que decide quais saem.
 *
 * <p>A lista padrão fica em {@link #DEFAULT_ALLOWED}. A propriedade {@value
 * #ALLOWED_FIELDS_PROPERTY} a substitui inteira: um campo acrescentado passa a sair e um campo
 * retirado deixa de sair. Um nome fora dos campos próprios do evento é procurado nos pares chave e
 * valor do evento e depois no MDC.
 */
public final class LogFields {

  /** Propriedade com a lista de campos que podem sair no log. */
  public static final String ALLOWED_FIELDS_PROPERTY = "okei.logging.allowed-fields";

  /** Instante do evento em UTC, ISO-8601 com {@code Z}. */
  public static final String TIMESTAMP = "timestamp";

  public static final String LEVEL = "level";
  public static final String LOGGER = "logger";
  public static final String THREAD = "thread";

  /** Mensagem formatada, com e-mail e telefone mascarados. */
  public static final String MESSAGE = "message";

  /** Request id gravado no MDC pelo filtro do kernel. */
  public static final String REQUEST_ID = RequestId.MDC_KEY;

  /** Classe da exceção do evento. */
  public static final String ERROR_TYPE = "error_type";

  /** Pilha da exceção, sem as mensagens das exceções. */
  public static final String ERROR_STACK = "error_stack";

  /** Allowlist usada quando a propriedade não está configurada. */
  public static final List<String> DEFAULT_ALLOWED =
      List.of(TIMESTAMP, LEVEL, LOGGER, THREAD, MESSAGE, REQUEST_ID, ERROR_TYPE, ERROR_STACK);

  private LogFields() {}

  /**
   * Allowlist em vigor: a lista da propriedade, sem espaços nas pontas, sem itens vazios e sem
   * repetição, na ordem em que foi escrita. Sem a propriedade, vale {@link #DEFAULT_ALLOWED}.
   *
   * @throws IllegalStateException se a propriedade existe e não sobra nenhum campo, o que faria
   *     toda linha sair como {@code {}}; a aplicação não sobe
   */
  public static List<String> allowedFields(Environment environment) {
    return Binder.get(environment)
        .bind(ALLOWED_FIELDS_PROPERTY, Bindable.listOf(String.class))
        .map(LogFields::normalize)
        .map(LogFields::requireNotEmpty)
        .orElse(DEFAULT_ALLOWED);
  }

  static List<String> normalize(List<String> fields) {
    Set<String> normalized = new LinkedHashSet<>();
    for (String field : fields) {
      String trimmed = field.strip();
      if (!trimmed.isEmpty()) {
        normalized.add(trimmed);
      }
    }
    return List.copyOf(normalized);
  }

  private static List<String> requireNotEmpty(List<String> fields) {
    if (fields.isEmpty()) {
      throw new IllegalStateException(
          ALLOWED_FIELDS_PROPERTY
              + " is set but lists no field; remove it to use the default list");
    }
    return fields;
  }
}
