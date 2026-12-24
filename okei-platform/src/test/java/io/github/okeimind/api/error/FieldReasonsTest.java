package io.github.okeimind.api.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import archfixtures.fieldreasons.api.OtherRule;
import archfixtures.fieldreasons.api.OwnRule;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.github.okeimind.shared.FieldViolation;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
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
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.MethodParameter;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.RequestBody;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tabela de restrição para motivo do 422 das regras de campo. A lista esperada (restrição, valor e
 * motivo) fica fixa aqui. As restrições usadas nos DTOs dos controllers de produção estão todas na
 * tabela, e a varredura que confere isso reprova as iscas de {@code archfixtures.fieldreasons}.
 */
class FieldReasonsTest {

  /**
   * Motivos próprios das rotas de produção. Lista fixa: um motivo novo entra aqui no mesmo commit
   * em que o módulo dono o declara.
   */
  private static final List<OwnReason> PRODUCTION_OWN_REASONS = List.of();

  private static final Instant PAST = Instant.parse("2000-01-01T00:00:00Z");
  private static final Instant FUTURE = Instant.parse("2999-01-01T00:00:00Z");

  private static ValidatorFactory factory;
  private static Validator validator;

  private final FieldReasons reasons = new FieldReasons(List.of());

  /** Um campo por restrição. */
  record Fields(
      @NotNull Object notNull,
      @NotBlank String notBlank,
      @NotEmpty List<String> notEmpty,
      @Size(min = 1) String sizeOneText,
      @Size(min = 1) List<String> sizeOneList,
      @Size(min = 1) Map<String, String> sizeOneMap,
      @Size(min = 1) int[] sizeOneArray,
      @Size(min = 3, max = 5) String sizeText,
      @Size(min = 2, max = 3) List<String> sizeList,
      @Min(10) int min,
      @Max(10) int max,
      @DecimalMin("1.5") BigDecimal decimalMin,
      @DecimalMax("1.5") BigDecimal decimalMax,
      @Positive int positive,
      @PositiveOrZero int positiveOrZero,
      @Negative int negative,
      @NegativeOrZero int negativeOrZero,
      @Future Instant future,
      @FutureOrPresent Instant futureOrPresent,
      @Past Instant past,
      @PastOrPresent Instant pastOrPresent,
      @Pattern(regexp = "[a-z]+") String pattern,
      @Email String email,
      @Digits(integer = 2, fraction = 1) BigDecimal digits,
      @OwnRule Object own) {}

  @BeforeAll
  static void startValidator() {
    factory = Validation.buildDefaultValidatorFactory();
    validator = factory.getValidator();
  }

  @AfterAll
  static void closeValidator() {
    factory.close();
  }

  static Stream<Arguments> table() {
    return Stream.of(
        Arguments.of("notNull", null, "required"),
        Arguments.of("notBlank", null, "required"),
        Arguments.of("notBlank", "", "required"),
        Arguments.of("notBlank", " \t ", "required"),
        Arguments.of("notEmpty", null, "required"),
        Arguments.of("notEmpty", List.of(), "required"),
        Arguments.of("sizeOneText", "", "required"),
        Arguments.of("sizeOneList", List.of(), "required"),
        Arguments.of("sizeOneMap", Map.of(), "required"),
        Arguments.of("sizeOneArray", new int[0], "required"),
        Arguments.of("sizeText", "", "required"),
        Arguments.of("sizeText", "ab", "too_short"),
        Arguments.of("sizeText", "abcdef", "too_long"),
        Arguments.of("sizeList", List.of(), "required"),
        Arguments.of("sizeList", List.of("a"), "too_short"),
        Arguments.of("sizeList", List.of("a", "b", "c", "d"), "too_long"),
        Arguments.of("min", 9, "out_of_range"),
        Arguments.of("max", 11, "out_of_range"),
        Arguments.of("decimalMin", new BigDecimal("1.4"), "out_of_range"),
        Arguments.of("decimalMax", new BigDecimal("1.6"), "out_of_range"),
        Arguments.of("positive", 0, "out_of_range"),
        Arguments.of("positiveOrZero", -1, "out_of_range"),
        Arguments.of("negative", 0, "out_of_range"),
        Arguments.of("negativeOrZero", 1, "out_of_range"),
        Arguments.of("future", PAST, "out_of_range"),
        Arguments.of("futureOrPresent", PAST, "out_of_range"),
        Arguments.of("past", FUTURE, "out_of_range"),
        Arguments.of("pastOrPresent", FUTURE, "out_of_range"),
        Arguments.of("pattern", "A1", "invalid_format"),
        Arguments.of("pattern", "", "required"),
        Arguments.of("email", "not-an-email", "invalid_format"),
        // Fora da tabela: o motivo comum de formato, nunca o nome da restrição.
        Arguments.of("digits", new BigDecimal("123.45"), "invalid_format"),
        Arguments.of("own", "x", "invalid_format"));
  }

  @ParameterizedTest(name = "{0} com {1} dá {2}")
  @MethodSource("table")
  void eachConstraintGivesTheReasonOfTheContract(
      String field, @Nullable Object value, String reason) {
    assertThat(reasons.of(violation(field, value))).isEqualTo(reason);
  }

  @Test
  void ownReasonIsDeclaredInTheTable() {
    FieldReasons withOwn =
        new FieldReasons(List.of(OwnReason.of(OwnRule.class, "refused_by_the_operation")));

    assertThat(withOwn.of(violation("own", "x"))).isEqualTo("refused_by_the_operation");
    assertThat(withOwn.of(violation("own", ""))).isEqualTo("required");
    assertThat(withOwn.covers(OwnRule.class)).isTrue();
    assertThat(reasons.covers(OwnRule.class)).isFalse();
  }

  @Test
  void ownReasonIsSnakeCaseAndDiffersFromTheCommonOnes() {
    assertThatThrownBy(() -> OwnReason.of(OwnRule.class, "RefusedByTheOperation"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> OwnReason.of(OwnRule.class, "invalid_format"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /** Erro de um {@code Validator} do Spring, sem violação: vale o código, pela mesma tabela. */
  @Test
  void codeWithoutAViolationUsesTheSameTable() {
    FieldReasons withOwn =
        new FieldReasons(
            List.of(OwnReason.ofCode("email_or_phone_required", "email_or_phone_required")));

    assertThat(reasonOf(withOwn, "NotEmpty")).isEqualTo("required");
    assertThat(reasonOf(withOwn, "Max")).isEqualTo("out_of_range");
    assertThat(reasonOf(withOwn, "Pattern")).isEqualTo("invalid_format");
    assertThat(reasonOf(withOwn, "required")).isEqualTo("required");
    assertThat(reasonOf(withOwn, "email_or_phone_required")).isEqualTo("email_or_phone_required");
    assertThat(reasonOf(reasons, "email_or_phone_required")).isEqualTo("invalid_format");
    assertThat(reasonOf(withOwn, "typeMismatch")).isEqualTo("invalid_format");
    assertThat(reasonOf(withOwn, "Digits")).isEqualTo("invalid_format");
    assertThat(withOwn.of(null, null)).isEqualTo("invalid_format");
    assertThat(withOwn.of(new String[] {"Size"}, List.of())).isEqualTo("required");
  }

  // Um item por campo

  /** Um campo por par de violações. */
  record Doubled(
      @Size(max = 3) @Pattern(regexp = "[a-z]+") String longAndMalformed,
      @NotBlank @Size(min = 3) String blankAndShort,
      @OwnRule @Pattern(regexp = "[a-z]+") String ownAndMalformed,
      @OwnRule @OtherRule String twoOwn) {}

  @Test
  void fieldWithTwoViolationsHasOneItemWithTheFirstReasonOfTheContract() throws Exception {
    List<OwnReason> own =
        List.of(
            OwnReason.of(OwnRule.class, "b_refused_by_the_operation"),
            OwnReason.of(OtherRule.class, "a_refused_by_the_operation"));
    Doubled body = new Doubled("ABCDE", " ", "A", "x");
    assertThat(validator.validate(body)).hasSize(8);
    KeylessFieldValidator keyless = new KeylessFieldValidator();
    keyless.afterPropertiesSet();
    BeanPropertyBindingResult errors = new BeanPropertyBindingResult(body, "body");
    keyless.validate(body, errors);
    keyless.close();
    MethodParameter parameter =
        new MethodParameter(FieldReasonsTest.class.getDeclaredMethod("endpoint", Doubled.class), 0);

    assertThat(
            new ValidationFields(JsonMapper.builder().build(), own)
                .of(new MethodArgumentNotValidException(parameter, errors)))
        .containsExactly(
            new FieldViolation("longAndMalformed", "too_long"),
            new FieldViolation("blankAndShort", "required"),
            new FieldViolation("ownAndMalformed", "invalid_format"),
            new FieldViolation("twoOwn", "a_refused_by_the_operation"));
  }

  @SuppressWarnings("unused")
  private void endpoint(@RequestBody Doubled body) {}

  // Varredura das restrições dos controllers

  @Test
  void everyConstraintReachedByAProductionControllerIsInTheTable() {
    JavaClasses production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .withImportOption(location -> !location.contains("/io/github/okeimind/devtools/"))
            .importPackages("io.github.okeimind");

    FieldConstraintScan scan =
        FieldConstraintScan.of(
            production, validator, new FieldReasons(PRODUCTION_OWN_REASONS)::covers);

    assertThat(scan.visited()).contains(ContainerErrorController.class.getName());
    assertThat(scan.uncovered()).isEmpty();
  }

  @Test
  void constraintOutsideTheTableIsRejectedByTheScan() {
    String base = "archfixtures.fieldreasons.api.";
    FieldConstraintScan scan = scan("archfixtures.fieldreasons.api");

    assertThat(scan.visited())
        .containsExactlyInAnyOrder(
            base + "AmountController",
            base + "AmountController$Order",
            base + "AmountController$Line",
            base + "OwnRuleController",
            base + "OwnRuleController$Person",
            base + "OwnRuleController$Contact",
            base + "OwnRuleController$Pair");
    assertThat(scan.uncovered())
        .containsExactlyInAnyOrder(
            base + "AmountController$Line.amount uses @jakarta.validation.constraints.Digits",
            base + "OwnRuleController$Contact.phone uses @" + base + "OwnRule",
            base + "OwnRuleController$Pair uses @" + base + "OwnRule",
            base + "OwnRuleController.list parameter 0 uses @" + base + "OwnRule");
  }

  @Test
  void controllerWithOnlyListedConstraintsPassesTheScan() {
    FieldConstraintScan scan = scan("archfixtures.fieldreasons.covered");

    assertThat(scan.visited())
        .contains(
            "archfixtures.fieldreasons.covered.CoveredController$Note",
            "archfixtures.fieldreasons.covered.CoveredController$Tag");
    assertThat(scan.uncovered()).isEmpty();
  }

  private FieldConstraintScan scan(String fixtures) {
    return FieldConstraintScan.of(
        new ClassFileImporter().importPackages(fixtures), validator, reasons::covers);
  }

  private static String reasonOf(FieldReasons reasons, String code) {
    return reasons.of(new String[] {code + ".body.field", code + ".field", code}, null);
  }

  private static ConstraintViolation<Fields> violation(String field, @Nullable Object value) {
    Set<ConstraintViolation<Fields>> violations =
        validator.validateValue(Fields.class, field, value);
    assertThat(violations).as(field).hasSize(1);
    return violations.iterator().next();
  }
}
