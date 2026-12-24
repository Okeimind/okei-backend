package io.github.okeimind.api.error;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.json.FieldNames;
import io.github.okeimind.shared.ErrorResponse;
import io.github.okeimind.shared.FieldViolation;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Valid;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import jakarta.validation.constraints.NotBlank;
import java.lang.reflect.Method;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.springframework.web.context.request.ServletWebRequest;

/**
 * Nome do campo das recusas da Bean Validation, pelo {@link KeylessFieldValidator} e pelo {@link
 * ViolationPaths}: a chave de mapa, que vem do cliente, nunca entra no nome; os nomes do DTO e os
 * índices de lista ficam. Inclui o erro de um {@code Validator} do Spring, sem violação por trás, e
 * o nome acima do teto do {@link FieldNames}.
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
    assertThat(ViolationPaths.of(plain("attrs[" + secret + "]"))).isEqualTo("attrs[]");
    assertThat(ViolationPaths.of(plain("attrs[" + secret + "].name"))).isEqualTo("attrs[].name");
    assertThat(ViolationPaths.of(plain("items[3].name"))).isEqualTo("items[3].name");
    assertThat(ViolationPaths.of(plain("items[3][4]"))).isEqualTo("items[3][4]");
    assertThat(ViolationPaths.of(plain("signers"))).isEqualTo("signers");
    assertThat(ViolationPaths.of(plain("attrs[" + secret))).isEqualTo("attrs[]");
    assertThat(ViolationPaths.of(plain("a[" + secret + "].b[" + secret + "]")))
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
            new FieldViolation("attrs[]", "not_blank"),
            new FieldViolation("items[2].name", "not_blank"));
  }

  @SuppressWarnings("unused")
  private void endpoint(Object body) {}

  @Test
  void nameAboveTheCeilingIsReplaced() {
    assertThat(ViolationPaths.of(plain("n".repeat(65)))).isEqualTo(FieldNames.INVALID);
    assertThat(ViolationPaths.of(plain("n".repeat(64)))).isEqualTo("n".repeat(64));
  }

  private static List<String> fields(Body body) {
    BeanPropertyBindingResult errors = new BeanPropertyBindingResult(body, "body");
    keyless.validate(body, errors);
    assertThat(errors.getFieldErrors())
        .allSatisfy(error -> assertThat(error.getField()).doesNotContainPattern("\\[[^0-9\\]]"));
    Set<ConstraintViolation<Body>> violations = validator.validate(body);
    assertThat(errors.getFieldErrorCount()).isEqualTo(violations.size()).isPositive();
    return errors.getFieldErrors().stream().map(ViolationPaths::of).toList();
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
