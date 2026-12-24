package io.github.okeimind.api.error;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.okeimind.api.json.FieldNames;
import io.github.okeimind.shared.ErrorResponse;
import io.github.okeimind.shared.FieldViolation;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Valid;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import java.lang.reflect.Method;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.context.request.ServletWebRequest;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

/**
 * Nome do campo das recusas da Bean Validation, pelo {@link KeylessFieldValidator} e pelo {@link
 * ValidationFields}: o nome é o do JSON, pelo Jackson, e nunca o nome Java; a chave de mapa, que
 * vem do cliente, nunca entra no nome; o índice de lista fica. Inclui o erro de um {@code
 * Validator} do Spring, sem violação por trás, e o nome acima do teto do {@link FieldNames}, nos
 * dois ramos.
 */
class FieldPathsTest {

  private static final SecureRandom RANDOM = new SecureRandom();

  private static ValidatorFactory factory;
  private static Validator validator;
  private static KeylessFieldValidator keyless;

  record Item(@NotBlank String name) {}

  record Body(
      Map<String, @NotBlank String> attrs,
      List<@Valid Item> items,
      List<@NotBlank String> tags,
      Map<String, @Valid Item> byKey) {}

  record Entry(@JsonProperty("display_name") @NotBlank String displayName) {}

  record Address(@JsonProperty("postal_code") @NotBlank String postalCode) {}

  record Profile(
      @JsonProperty("display_name") @NotBlank String displayName,
      @Valid Address address,
      List<@Valid Entry> items,
      Map<String, @Valid Entry> byKey,
      List<List<@Valid Entry>> grid,
      Optional<@Valid Entry> extra,
      @NotBlank String plainName) {}

  /** Classe com getters, um campo renomeado e uma regra que o Jackson não lê do corpo. */
  static class Base {
    @JsonProperty("base_name")
    @NotBlank
    private String baseName = "";

    public String getBaseName() {
      return baseName;
    }

    public void setBaseName(String baseName) {
      this.baseName = baseName;
    }
  }

  static class Range extends Base {
    @JsonProperty("starts_at")
    @NotBlank
    private String startsAt = "";

    @JsonIgnore @NotBlank private String internalNote = "";

    public String getStartsAt() {
      return startsAt;
    }

    public void setStartsAt(String startsAt) {
      this.startsAt = startsAt;
    }

    public String getInternalNote() {
      return internalNote;
    }

    @AssertTrue
    public boolean isStartBeforeEnd() {
      return false;
    }
  }

  record Schedule(@Valid Range range) {}

  @BeforeAll
  static void startValidator() {
    factory = Validation.buildDefaultValidatorFactory();
    validator = factory.getValidator();
    keyless = new KeylessFieldValidator();
    keyless.afterPropertiesSet();
  }

  @AfterAll
  static void closeValidator() {
    factory.close();
    keyless.close();
  }

  @Test
  void mapKeysNeverReachTheFieldNameAndListIndexesStay() {
    String secret = "k" + HexFormat.of().formatHex(bytes(16));
    Map<String, String> attrs = new LinkedHashMap<>();
    attrs.put(secret, "");
    Map<String, Item> byKey = new LinkedHashMap<>();
    byKey.put("x" + secret, new Item(" "));
    Body body =
        new Body(attrs, List.of(new Item("ok"), new Item("")), List.of("a", "", "b"), byKey);

    List<String> fields = fields(body);

    assertThat(fields)
        .containsExactlyInAnyOrder("attrs[]", "items[1].name", "tags[1]", "byKey[].name");
    assertThat(String.join(" ", fields))
        .doesNotContain(secret)
        .doesNotContain(secret.substring(0, 8));
  }

  // Nome no JSON

  @Test
  void renamedPropertyHasTheNameOfTheJson() {
    assertThat(names(profile("", null, List.of(), Map.of()))).containsExactly("display_name");
  }

  @Test
  void renamedPropertyOfANestedObjectHasTheNameOfTheJson() {
    assertThat(names(profile("ok", new Address(" "), List.of(), Map.of())))
        .containsExactly("address.postal_code");
  }

  @Test
  void renamedPropertyOfAListElementHasTheNameOfTheJson() {
    assertThat(names(profile("ok", null, List.of(new Entry("ok"), new Entry("")), Map.of())))
        .containsExactly("items[1].display_name");
  }

  @Test
  void renamedPropertyOfAMapValueKeepsTheKeyOut() {
    assertThat(names(profile("ok", null, List.of(), Map.of("secret", new Entry("")))))
        .containsExactly("byKey[].display_name");
  }

  @Test
  void nestedListsAndOptionalReachTheRenamedProperty() {
    Profile profile =
        new Profile(
            "ok",
            null,
            List.of(),
            Map.of(),
            List.of(List.of(), List.of(new Entry("ok"), new Entry(""))),
            Optional.of(new Entry("")),
            "ok");

    assertThat(names(profile)).containsExactly("grid[1][1].display_name", "extra.display_name");
  }

  /** Sem {@code @JsonProperty}, vale a regra de nomes do Jackson do contexto. */
  @Test
  void propertyWithoutAnAnnotationFollowsTheNamingRuleOfTheMapper() {
    Profile profile =
        new Profile(
            "", null, List.of(), Map.of("k", new Entry("")), List.of(), Optional.empty(), "");
    JsonMapper snake =
        JsonMapper.builder().propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).build();

    assertThat(names(profile)).containsExactly("display_name", "byKey[].display_name", "plainName");
    assertThat(names(profile, snake))
        .containsExactly("display_name", "by_key[].display_name", "plain_name");
  }

  /**
   * Classe no lugar do record: os campos da superclasse vêm antes, e a regra sobre uma propriedade
   * que o Jackson não lê sai no objeto que a contém, sem o nome Java.
   */
  @Test
  void propertyThatTheJsonDoesNotHaveIsReportedOnTheObjectAroundIt() {
    assertThat(names(new Range())).containsExactly("base_name", "starts_at", "body");
    assertThat(names(new Schedule(new Range())))
        .containsExactly("range", "range.base_name", "range.starts_at");
  }

  // Teto de 64 no caminho do DTO

  record Deep63(@JsonProperty(NAME_31) @NotBlank String inner) {}

  record Deep64(@JsonProperty(NAME_32) @NotBlank String inner) {}

  record Ceiling(@JsonProperty(NAME_32) @Valid Deep63 fits) {}

  record AboveCeiling(@JsonProperty(NAME_32) @Valid Deep64 tooLong) {}

  private static final String NAME_31 = "nested_name_with_thirty_one_let";
  private static final String NAME_32 = "nested_name_with_thirty_two_lett";

  @Test
  void pathOfADtoAboveTheCeilingIsReplacedAndAtTheCeilingIsKept() {
    assertThat(NAME_32 + "." + NAME_31).hasSize(64);

    assertThat(names(new Ceiling(new Deep63("")))).containsExactly(NAME_32 + "." + NAME_31);
    assertThat(names(new AboveCeiling(new Deep64("")))).containsExactly(FieldNames.INVALID);
  }

  /** A chave com 200 caracteres e símbolos fora do alfabeto também some. */
  @Test
  void longAndOddKeysAreDropped() {
    Map<String, String> attrs = new LinkedHashMap<>();
    attrs.put("a]b[c." + "z".repeat(200) + "  @", "");
    Body body = new Body(attrs, List.of(), List.of(), Map.of());

    assertThat(fields(body)).containsExactly("attrs[]");
  }

  /** Erro de um {@code Validator} do Spring, sem violação: o texto entre colchetes sai. */
  @Test
  void fieldErrorWithoutAViolationDropsBracketedKeys() {
    String secret = HexFormat.of().formatHex(bytes(12));
    assertThat(nameOf(plain("attrs[" + secret + "]"))).isEqualTo("attrs[]");
    assertThat(nameOf(plain("attrs[" + secret + "].name"))).isEqualTo("attrs[].name");
    assertThat(nameOf(plain("items[3].name"))).isEqualTo("items[3].name");
    assertThat(nameOf(plain("items[3][4]"))).isEqualTo("items[3][4]");
    assertThat(nameOf(plain("signers"))).isEqualTo("signers");
    assertThat(nameOf(plain("attrs[" + secret))).isEqualTo("attrs[]");
    assertThat(nameOf(plain("a[" + secret + "].b[" + secret + "]")))
        .isEqualTo("a[]")
        .doesNotContain(secret);
  }

  /**
   * Pelo {@link ApiExceptionHandler}: o erro de corpo com a chave no nome, sem violação por trás
   * (como o de um {@code Validator} do Spring), sai sem a chave no 422.
   */
  @Test
  void handlerDropsTheKeyFromTheResponse() throws Exception {
    String secret = HexFormat.of().formatHex(bytes(12));
    BeanPropertyBindingResult errors = new BeanPropertyBindingResult(new Object(), "body");
    errors.addError(plain("attrs[" + secret + "]"));
    errors.addError(plain("items[2].name"));
    Method method = FieldPathsTest.class.getDeclaredMethod("endpoint", Object.class);
    MethodArgumentNotValidException exception =
        new MethodArgumentNotValidException(new MethodParameter(method, 0), errors);

    ResponseEntity<Object> response =
        new ApiExceptionHandler()
            .handleException(exception, new ServletWebRequest(new MockHttpServletRequest()));

    assertThat(response).isNotNull();
    ErrorResponse body = (ErrorResponse) response.getBody();
    assertThat(body).isNotNull();
    assertThat(body.error().fields())
        .containsExactly(
            new FieldViolation("attrs[]", "required"),
            new FieldViolation("items[2].name", "required"));
  }

  @SuppressWarnings("unused")
  private void endpoint(Object body) {}

  @Test
  void nameAboveTheCeilingIsReplaced() {
    assertThat(nameOf(plain("n".repeat(65)))).isEqualTo(FieldNames.INVALID);
    assertThat(nameOf(plain("n".repeat(64)))).isEqualTo("n".repeat(64));
  }

  private static List<String> fields(Body body) {
    BeanPropertyBindingResult errors = new BeanPropertyBindingResult(body, "body");
    keyless.validate(body, errors);
    assertThat(errors.getFieldErrors())
        .allSatisfy(error -> assertThat(error.getField()).doesNotContainPattern("\\[[^0-9\\]]"));
    Set<ConstraintViolation<Body>> violations = validator.validate(body);
    assertThat(errors.getFieldErrorCount()).isEqualTo(violations.size()).isPositive();
    return names(body);
  }

  /** Nomes que saem na resposta para o corpo validado pelo validador da aplicação. */
  private static List<String> names(Object body) {
    return names(body, JsonMapper.builder().build());
  }

  private static List<String> names(Object body, JsonMapper json) {
    BeanPropertyBindingResult errors = new BeanPropertyBindingResult(body, "body");
    keyless.validate(body, errors);
    return named(errors, json);
  }

  private static String nameOf(FieldError error) {
    BeanPropertyBindingResult errors = new BeanPropertyBindingResult(new Object(), "body");
    errors.addError(error);
    return named(errors, JsonMapper.builder().build()).getFirst();
  }

  private static List<String> named(BeanPropertyBindingResult errors, JsonMapper json) {
    try {
      Method method = FieldPathsTest.class.getDeclaredMethod("jsonEndpoint", Object.class);
      return new ValidationFields(json, List.of())
          .of(new MethodArgumentNotValidException(new MethodParameter(method, 0), errors)).stream()
              .map(FieldViolation::field)
              .toList();
    } catch (NoSuchMethodException missing) {
      throw new IllegalStateException(missing);
    }
  }

  @SuppressWarnings("unused")
  private void jsonEndpoint(@RequestBody Object body) {}

  private static Profile profile(
      String displayName, Address address, List<Entry> items, Map<String, Entry> byKey) {
    return new Profile(
        displayName, address, items, byKey, List.of(), Optional.empty(), "plain name");
  }

  private static FieldError plain(String field) {
    return new FieldError("body", field, "rejected", false, new String[] {"NotBlank"}, null, null);
  }

  private static byte[] bytes(int length) {
    byte[] bytes = new byte[length];
    RANDOM.nextBytes(bytes);
    return bytes;
  }
}
