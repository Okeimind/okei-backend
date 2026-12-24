package io.github.okeimind.api.error;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.FutureOrPresent;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Negative;
import jakarta.validation.constraints.NegativeOrZero;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Past;
import jakarta.validation.constraints.PastOrPresent;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.lang.annotation.Annotation;
import java.lang.reflect.Array;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Tabela de restrição para motivo do 422 das regras de campo. Os motivos são os do contrato, e o
 * nome da restrição nunca sai: a que não está na tabela, nem foi declarada com {@link OwnReason},
 * dá {@code invalid_format}. Texto ou lista vazios dão sempre {@code required}, qualquer que seja a
 * restrição violada.
 */
final class FieldReasons {

  static final String REQUIRED = "required";
  static final String TOO_SHORT = "too_short";
  static final String TOO_LONG = "too_long";
  static final String OUT_OF_RANGE = "out_of_range";
  static final String INVALID_FORMAT = "invalid_format";

  /** Motivos comuns, na ordem em que um vence o outro no mesmo campo. */
  static final List<String> ORDER =
      List.of(REQUIRED, TOO_SHORT, TOO_LONG, OUT_OF_RANGE, INVALID_FORMAT);

  /** A ordem do contrato entre dois motivos do mesmo campo: os comuns, depois os próprios. */
  static final Comparator<String> PRECEDENCE =
      Comparator.<String>comparingInt(
              reason -> ORDER.contains(reason) ? ORDER.indexOf(reason) : ORDER.size())
          .thenComparing(Comparator.naturalOrder());

  /**
   * Motivo de cada restrição, menos o {@link Size}, que dá {@code too_short} ou {@code too_long}
   * conforme o lado violado.
   */
  private static final Map<Class<? extends Annotation>, String> TABLE =
      Map.ofEntries(
          Map.entry(NotNull.class, REQUIRED),
          Map.entry(NotBlank.class, REQUIRED),
          Map.entry(NotEmpty.class, REQUIRED),
          Map.entry(Min.class, OUT_OF_RANGE),
          Map.entry(Max.class, OUT_OF_RANGE),
          Map.entry(DecimalMin.class, OUT_OF_RANGE),
          Map.entry(DecimalMax.class, OUT_OF_RANGE),
          Map.entry(Positive.class, OUT_OF_RANGE),
          Map.entry(PositiveOrZero.class, OUT_OF_RANGE),
          Map.entry(Negative.class, OUT_OF_RANGE),
          Map.entry(NegativeOrZero.class, OUT_OF_RANGE),
          Map.entry(Future.class, OUT_OF_RANGE),
          Map.entry(FutureOrPresent.class, OUT_OF_RANGE),
          Map.entry(Past.class, OUT_OF_RANGE),
          Map.entry(PastOrPresent.class, OUT_OF_RANGE),
          Map.entry(Pattern.class, INVALID_FORMAT),
          Map.entry(Email.class, INVALID_FORMAT));

  private static final Map<String, String> BY_CODE =
      TABLE.entrySet().stream()
          .collect(Collectors.toMap(entry -> entry.getKey().getSimpleName(), Map.Entry::getValue));

  private final Map<String, String> own;

  FieldReasons(Collection<OwnReason> own) {
    this.own = own.stream().collect(Collectors.toMap(OwnReason::rule, OwnReason::reason));
  }

  /** A restrição tem motivo na tabela, comum ou próprio. */
  boolean covers(Class<? extends Annotation> constraint) {
    return constraint == Size.class
        || TABLE.containsKey(constraint)
        || own.containsKey(constraint.getName());
  }

  /** Motivo de uma violação da Bean Validation. */
  String of(ConstraintViolation<?> violation) {
    Object value = violation.getInvalidValue();
    if (isEmpty(value)) {
      return REQUIRED;
    }
    Class<? extends Annotation> constraint =
        violation.getConstraintDescriptor().getAnnotation().annotationType();
    String declared = own.get(constraint.getName());
    if (declared != null) {
      return declared;
    }
    if (constraint == Size.class) {
      Object min = violation.getConstraintDescriptor().getAttributes().get("min");
      return min instanceof Integer least && sizeOf(value) < least ? TOO_SHORT : TOO_LONG;
    }
    return TABLE.getOrDefault(constraint, INVALID_FORMAT);
  }

  /**
   * Motivo de um erro sem violação por trás, como o de um {@code Validator} do Spring, pelo código
   * mais genérico, o último da lista. O código pode ser o nome de uma restrição da tabela, um dos
   * motivos comuns ou um código declarado com {@link OwnReason}.
   */
  String of(String @Nullable [] codes, @Nullable Object rejected) {
    if (isEmpty(rejected)) {
      return REQUIRED;
    }
    if (codes == null || codes.length == 0) {
      return INVALID_FORMAT;
    }
    String code = codes[codes.length - 1];
    String declared = own.get(code);
    if (declared != null) {
      return declared;
    }
    return ORDER.contains(code) ? code : BY_CODE.getOrDefault(code, INVALID_FORMAT);
  }

  private static boolean isEmpty(@Nullable Object value) {
    return sizeOf(value) == 0;
  }

  /** Tamanho de texto, lista, mapa ou array; -1 para o que não tem tamanho. */
  private static int sizeOf(@Nullable Object value) {
    return switch (value) {
      case CharSequence text -> text.length();
      case Collection<?> items -> items.size();
      case Map<?, ?> entries -> entries.size();
      case null -> -1;
      default -> value.getClass().isArray() ? Array.getLength(value) : -1;
    };
  }
}
