package io.github.okeimind.api.validation;

import io.github.okeimind.idempotency.Idempotent;
import io.github.okeimind.idempotency.IdempotentResource;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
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
      @Valid @RequestBody NewNote body, @RequestParam("tag") @Size(max = 8) String tag) {
    return create(body);
  }
}
