package io.github.okeimind.api.security;

import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.tenancy.internal.DeclaredScope;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Controller só de teste, em {@code /v1/test}. Lê e grava a tabela-isca no escopo de tenant do ator
 * troca o rótulo, apaga e devolve o que o ator diz: credencial, escopo e conta-alvo. A conta-alvo
 * vem do caminho {@code /v1/test/on-behalf/{conta}/...}, só no teste. Cada método declara o escopo
 * de API.
 */
@TestComponent
@RestController
@RequestMapping("/v1/test")
class ApiTestController {

  /** Vezes que o corpo de um método rodou: o 403 de escopo vem antes. */
  static final AtomicInteger BODY_CALLS = new AtomicInteger();

  private final TenantContext tenants;
  private final ApiBaitRepository baits;

  ApiTestController(TenantContext tenants, ApiBaitRepository baits) {
    this.tenants = tenants;
    this.baits = baits;
  }

  @GetMapping("/baits")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Map<String, Object> list(@AuthenticationPrincipal RequestActor actor) {
    BODY_CALLS.incrementAndGet();
    return describe(actor, tenants.call(actor.scope(), status -> baits.labels()));
  }

  @GetMapping("/baits/{label}")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Map<String, Object> read(
      @AuthenticationPrincipal RequestActor actor, @PathVariable String label) {
    BODY_CALLS.incrementAndGet();
    List<String> found = tenants.call(actor.scope(), status -> baits.withLabel(label));
    if (found.isEmpty()) {
      throw notFound();
    }
    return describe(actor, found);
  }

  @PostMapping("/baits")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @ResponseStatus(HttpStatus.CREATED)
  Map<String, Object> create(
      @AuthenticationPrincipal RequestActor actor, @RequestBody Map<String, String> body) {
    BODY_CALLS.incrementAndGet();
    TenantScope scope = actor.scope();
    UUID account = scope.accountId();
    if (account == null) {
      throw new DomainException(ErrorStatus.UNPROCESSABLE_CONTENT, "account_required", "Conta.");
    }
    String label = body.getOrDefault("label", "created");
    tenants.run(
        scope, status -> baits.insert(scope.organizationId(), account, scope.environment(), label));
    return describe(actor, List.of(label));
  }

  @PutMapping("/baits/{label}")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  Map<String, Object> rename(
      @AuthenticationPrincipal RequestActor actor,
      @PathVariable String label,
      @RequestBody Map<String, String> body) {
    BODY_CALLS.incrementAndGet();
    String newLabel = body.getOrDefault("label", label);
    int changed = tenants.call(actor.scope(), status -> baits.rename(label, newLabel));
    if (changed == 0) {
      throw notFound();
    }
    return describe(actor, List.of(newLabel));
  }

  @DeleteMapping("/baits/{label}")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  Map<String, Object> remove(
      @AuthenticationPrincipal RequestActor actor, @PathVariable String label) {
    BODY_CALLS.incrementAndGet();
    int removed = tenants.call(actor.scope(), status -> baits.delete(label));
    if (removed == 0) {
      throw notFound();
    }
    return describe(actor, List.of(label));
  }

  @GetMapping("/on-behalf/{account}/baits")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Map<String, Object> listOnBehalf(
      @AuthenticationPrincipal RequestActor actor, @PathVariable String account) {
    return list(actor);
  }

  @GetMapping("/on-behalf/{account}/baits/{label}")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Map<String, Object> readOnBehalf(
      @AuthenticationPrincipal RequestActor actor,
      @PathVariable String account,
      @PathVariable String label) {
    return read(actor, label);
  }

  @PostMapping("/on-behalf/{account}/baits")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @ResponseStatus(HttpStatus.CREATED)
  Map<String, Object> createOnBehalf(
      @AuthenticationPrincipal RequestActor actor,
      @PathVariable String account,
      @RequestBody Map<String, String> body) {
    return create(actor, body);
  }

  @PutMapping("/on-behalf/{account}/baits/{label}")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  Map<String, Object> renameOnBehalf(
      @AuthenticationPrincipal RequestActor actor,
      @PathVariable String account,
      @PathVariable String label,
      @RequestBody Map<String, String> body) {
    return rename(actor, label, body);
  }

  @DeleteMapping("/on-behalf/{account}/baits/{label}")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  Map<String, Object> removeOnBehalf(
      @AuthenticationPrincipal RequestActor actor,
      @PathVariable String account,
      @PathVariable String label) {
    return remove(actor, label);
  }

  /** Rota exclusiva da credencial de organização. */
  @GetMapping("/accounts")
  @PreAuthorize("hasAuthority('SCOPE_accounts:manage')")
  Map<String, Object> accounts(@AuthenticationPrincipal RequestActor actor) {
    BODY_CALLS.incrementAndGet();
    return describe(actor, List.of());
  }

  /** Rota com um escopo que nenhuma credencial de teste tem. */
  @GetMapping("/webhooks")
  @PreAuthorize("hasAuthority('SCOPE_webhooks:manage')")
  Map<String, Object> webhooks(@AuthenticationPrincipal RequestActor actor) {
    BODY_CALLS.incrementAndGet();
    return describe(actor, List.of());
  }

  @GetMapping("/authentication-failure")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  void authenticationFailure() {
    throw new AuthenticationCredentialsNotFoundException("thrown by the test controller");
  }

  @GetMapping("/access-denied")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  void accessDenied() {
    throw new AccessDeniedException("thrown by the test controller");
  }

  @GetMapping("/boom")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  void boom(@RequestParam(required = false) @Nullable String detail) {
    throw new IllegalStateException("unexpected failure in test " + detail);
  }

  @GetMapping("/number")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Map<String, Integer> number(@RequestParam("value") int value) {
    return Map.of("value", value);
  }

  @PostMapping("/echo")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Map<String, String> echo(@RequestBody Map<String, String> body) {
    return Map.of("size", Integer.toString(body.size()));
  }

  /** Estado do contexto da requisição dentro do controller e dentro do {@code TenantContext}. */
  @GetMapping("/context")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  Map<String, Object> context(@AuthenticationPrincipal RequestActor actor) {
    Map<String, Object> state = new LinkedHashMap<>();
    state.put("thread", Thread.currentThread().getName());
    state.put("authenticated", SecurityContextHolder.getContext().getAuthentication() != null);
    state.put("declared_outside", DeclaredScope.current().isPresent());
    state.put(
        "declared_inside",
        tenants.call(actor.scope(), status -> DeclaredScope.current().isPresent()));
    return state;
  }

  @GetMapping("/context-failure")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
  void contextFailure(@AuthenticationPrincipal RequestActor actor) {
    tenants.run(
        actor.scope(),
        status -> {
          throw new IllegalStateException("failure inside the tenant context");
        });
  }

  private static DomainException notFound() {
    return new DomainException(ErrorStatus.NOT_FOUND, "not_found", "Recurso não encontrado.");
  }

  static Map<String, Object> describe(RequestActor actor, List<String> labels) {
    TenantScope scope = actor.scope();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("credential", actor.credentialId().toString());
    body.put("level", scope.level().name());
    body.put("environment", scope.environment());
    body.put("organization", scope.organizationId().toString());
    body.put("account", scope.accountId() == null ? "" : scope.accountId().toString());
    body.put("on_behalf_of", actor.onBehalfOf() == null ? "" : actor.onBehalfOf().toString());
    body.put("labels", labels);
    return body;
  }
}
