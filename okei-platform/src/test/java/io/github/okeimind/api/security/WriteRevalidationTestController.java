package io.github.okeimind.api.security;

import io.github.okeimind.idempotency.Idempotent;
import io.github.okeimind.idempotency.IdempotentResource;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Controller só de teste: gravações e leituras com cada escopo que administra acesso. */
@TestComponent
@RestController
@RequestMapping(WriteRevalidationTestController.PATH)
class WriteRevalidationTestController {

  static final String PATH = "/v1/test/revalidation";

  /** Vezes que o corpo de um método rodou. */
  static final AtomicInteger CALLS = new AtomicInteger();

  record Changed(UUID id) implements IdempotentResource {}

  @PostMapping("/credentials")
  @PreAuthorize("hasAuthority('SCOPE_credentials:manage')")
  @Idempotent(resource = "test_revalidation")
  ResponseEntity<?> credentials() {
    return changed();
  }

  @PutMapping("/accounts")
  @PreAuthorize("hasAuthority('SCOPE_accounts:manage')")
  ResponseEntity<?> accounts() {
    return changed();
  }

  @PatchMapping("/webhooks")
  @PreAuthorize("hasAuthority('SCOPE_webhooks:manage')")
  ResponseEntity<?> changeWebhook() {
    return changed();
  }

  @DeleteMapping("/webhooks")
  @PreAuthorize("hasAuthority('SCOPE_webhooks:manage')")
  ResponseEntity<?> removeWebhook() {
    return changed();
  }

  @GetMapping("/credentials")
  @PreAuthorize("hasAuthority('SCOPE_credentials:manage')")
  ResponseEntity<?> read() {
    return changed();
  }

  @PostMapping("/envelopes")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = "test_revalidation")
  ResponseEntity<?> envelopes() {
    return changed();
  }

  private static ResponseEntity<?> changed() {
    CALLS.incrementAndGet();
    return ResponseEntity.ok(new Changed(UUID.randomUUID()));
  }
}
