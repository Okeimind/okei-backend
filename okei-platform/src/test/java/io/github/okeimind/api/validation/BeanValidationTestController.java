package io.github.okeimind.api.validation;

import archfixtures.fieldreasons.api.OwnRule;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.okeimind.idempotency.Idempotent;
import io.github.okeimind.idempotency.IdempotentResource;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Controller só de teste, em {@code /v1/test/validation}, com um DTO de restrições de Bean
 * Validation recebido por {@code @Valid}. Conta as vezes que o método rodou, para o teste conferir
 * que o corpo inválido não chega a ele.
 */
@TestComponent
@RestController
@RequestMapping("/v1/test/validation")
class BeanValidationTestController {

  static final AtomicInteger CALLS = new AtomicInteger();

  /** Trecho do valor que o {@link #brokenReturn} devolve, gerado a cada execução. */
  static final String RETURNED = "r" + UUID.randomUUID().toString().substring(0, 7);

  /**
   * Pedido com um campo obrigatório, uma nota curta opcional, atributos com chave escolhida pelo
   * cliente e itens validados um a um.
   */
  record NewNote(
      @NotBlank String label,
      @Nullable @Size(max = 16) String note,
      @Nullable Map<String, @NotBlank String> attrs,
      @Nullable List<@Valid Item> items) {}

  record Item(@NotBlank String name) {}

  /**
   * Nomes trocados pelo {@code @JsonProperty}, com a declaração fora da ordem alfabética, e uma
   * lista antes do último campo.
   */
  record NewContact(
      @JsonProperty("display_name") @NotBlank String displayName,
      @Size(max = 3) @Pattern(regexp = "[a-z]+") String code,
      @Valid Address address,
      @Min(1) int amount,
      List<@Valid Line> items,
      @Digits(integer = 2, fraction = 1) BigDecimal balance,
      @OwnRule String agreement) {}

  record Address(@JsonProperty("postal_code") @NotBlank String postalCode) {}

  record Line(@JsonProperty("unit_name") @NotBlank String unitName, @Size(min = 3) String label) {}

  /** Um campo a mais do que o teto de {@code fields} mais quatro, do {@code w25} ao {@code w01}. */
  record Wide(
      @NotBlank String w25,
      @NotBlank String w24,
      @NotBlank String w23,
      @NotBlank String w22,
      @NotBlank String w21,
      @NotBlank String w20,
      @NotBlank String w19,
      @NotBlank String w18,
      @NotBlank String w17,
      @NotBlank String w16,
      @NotBlank String w15,
      @NotBlank String w14,
      @NotBlank String w13,
      @NotBlank String w12,
      @NotBlank String w11,
      @NotBlank String w10,
      @NotBlank String w09,
      @NotBlank String w08,
      @NotBlank String w07,
      @NotBlank String w06,
      @NotBlank String w05,
      @NotBlank String w04,
      @NotBlank String w03,
      @NotBlank String w02,
      @NotBlank String w01) {}

  /** Mapa com valor de uma lista fechada e chave que o cliente escolhe. */
  record Palette(Map<String, Color> colors) {}

  enum Color {
    RED,
    BLUE
  }

  record NoteCreated(UUID id, String label) implements IdempotentResource {}

  @PostMapping("/notes")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = "test_note")
  ResponseEntity<?> create(@Valid @RequestBody NewNote body) {
    CALLS.incrementAndGet();
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(new NoteCreated(UUID.randomUUID(), body.label()));
  }

  /**
   * O mesmo corpo com uma restrição num parâmetro de consulta: o Spring MVC passa a validar o
   * método inteiro, pela validação de método, e a recusa sai por outra exceção.
   */
  @PostMapping("/tagged-notes")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = "test_note")
  ResponseEntity<?> createTagged(
      @RequestParam("tag") @Size(max = 8) String tag, @Valid @RequestBody NewNote body) {
    return create(body);
  }

  @PostMapping("/contacts")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = "test_note")
  ResponseEntity<?> createContact(@Valid @RequestBody NewContact body) {
    CALLS.incrementAndGet();
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(new NoteCreated(UUID.randomUUID(), body.displayName()));
  }

  @PostMapping("/wide")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = "test_note")
  ResponseEntity<?> createWide(@Valid @RequestBody Wide body) {
    CALLS.incrementAndGet();
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(new NoteCreated(UUID.randomUUID(), body.w01()));
  }

  @PostMapping("/palettes")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = "test_note")
  ResponseEntity<?> createPalette(@Valid @RequestBody Palette body) {
    CALLS.incrementAndGet();
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(new NoteCreated(UUID.randomUUID(), body.toString()));
  }

  /** O valor devolvido não cumpre a restrição do próprio método: o erro é do servidor. */
  @GetMapping("/broken-returns/{size}")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  @Size(max = 8)
  String brokenReturn(@PathVariable("size") @Max(99) int size) {
    CALLS.incrementAndGet();
    return RETURNED.repeat(size);
  }

  /** Dois parâmetros com restrição, declarados fora da ordem alfabética. */
  @PostMapping("/wide-between")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = "test_note")
  ResponseEntity<?> createWideBetween(
      @RequestParam("until") @Size(max = 2) String until,
      @RequestParam("after") @Size(max = 2) String after,
      @Valid @RequestBody Wide body) {
    return createWide(body);
  }

  /** Parâmetros sem restrição, declarados antes do corpo. */
  @PostMapping("/counted-before")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = "test_note")
  ResponseEntity<?> createCountedBefore(
      @RequestParam("count") int count,
      @RequestParam("size") int size,
      @Valid @RequestBody NewNote body) {
    return create(body);
  }
}
