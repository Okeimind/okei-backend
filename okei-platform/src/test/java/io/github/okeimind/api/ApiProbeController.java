package io.github.okeimind.api;

import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Controller só de teste, em {@code /v1/test/probe}, para as sondas de corpo e de erro. */
@TestComponent
@RestController
@RequestMapping("/v1/test/probe")
public class ApiProbeController {

  /** Corpo com texto, número, objeto aninhado, lista de objetos e lista de inteiros. */
  public record Draft(
      @Nullable String name,
      @Nullable Integer count,
      @Nullable Nested nested,
      @Nullable List<Item> items,
      @Nullable List<Integer> list) {}

  public record Nested(@Nullable String label) {}

  public record Item(@Nullable String label) {}

  @PostMapping("/drafts")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  Map<String, Boolean> post(@RequestBody Draft draft) {
    ApiProbe.RECEIVED.set(draft);
    return Map.of("received", true);
  }

  @PutMapping("/drafts")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  Map<String, Boolean> put(@RequestBody Draft draft) {
    return post(draft);
  }

  @PatchMapping("/drafts")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  Map<String, Boolean> patch(@RequestBody Draft draft) {
    return post(draft);
  }

  @DeleteMapping("/drafts")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  Map<String, Boolean> delete(@RequestBody Draft draft) {
    return post(draft);
  }

  @PostMapping("/map")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  Map<String, Object> map(@RequestBody Map<String, Object> body) {
    ApiProbe.RECEIVED.set(body);
    return Map.of("size", body.size());
  }

  @GetMapping("/number")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Map<String, Integer> number(@RequestParam("value") int value) {
    return Map.of("value", value);
  }

  @GetMapping("/busy")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  void busy() {
    throw new DomainException(
        ErrorStatus.SERVICE_UNAVAILABLE,
        "service_unavailable",
        "Serviço indisponível no momento.",
        List.of(),
        Duration.ofSeconds(1));
  }

  /** Rota com um escopo que a credencial de teste não tem. */
  @GetMapping("/webhooks")
  @PreAuthorize("hasAuthority('SCOPE_webhooks:manage')")
  Map<String, Integer> webhooks() {
    return Map.of();
  }

  @GetMapping("/boom")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  void boom() {
    throw new IllegalStateException("unexpected failure in the probe");
  }
}
