package io.github.okeimind.idempotency;

import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorCodes;
import io.github.okeimind.shared.ErrorStatus;
import io.github.okeimind.shared.FieldViolation;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import jakarta.validation.Valid;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * Controller só de teste, em {@code /v1/test/idempotency}. Cria widgets na conta do escopo do ator,
 * cancela widget e devolve, na criação, um segredo de exibição única que não é gravado em lugar
 * nenhum. O cabeçalho {@code X-Test-Hold} retém a requisição dentro da transação, e {@code
 * X-Test-Fail} faz a transação falhar depois de o registro ser gravado ({@code before-commit}) ou
 * na hora do commit ({@code at-commit}).
 */
@TestComponent
@RestController
@RequestMapping("/v1/test/idempotency")
class IdempotencyTestController {

  static final String RESOURCE = "test_widget";
  static final String FAIL = "X-Test-Fail";

  private static final SecureRandom RANDOM = new SecureRandom();

  /** Vezes que o corpo de um método rodou. */
  static final AtomicInteger BUSINESS_CALLS = new AtomicInteger();

  private final TenantContext tenants;
  private final WidgetRepository widgets;
  private final TestHolds holds;
  private final UuidV7Generator ids;
  private final Clock clock;

  IdempotencyTestController(
      TenantContext tenants,
      WidgetRepository widgets,
      TestHolds holds,
      UuidV7Generator ids,
      Clock clock) {
    this.tenants = tenants;
    this.widgets = widgets;
    this.holds = holds;
    this.ids = ids;
    this.clock = clock;
  }

  /** Pedido de criação. O {@code note} é opcional. */
  record CreateWidget(String label, @Nullable String note) {}

  /** Resposta da criação, com o segredo de exibição única. */
  record WidgetCreated(UUID id, String label, String oneTimeSecret) implements IdempotentResource {}

  /** Widget como a repetição e o cancelamento o mostram, sem segredo. */
  record WidgetView(UUID id, String label, boolean canceled) implements IdempotentResource {}

  @PostMapping("/widgets")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = RESOURCE)
  ResponseEntity<?> create(
      @AuthenticationPrincipal RequestActor actor,
      @Valid @RequestBody CreateWidget body,
      @RequestHeader(name = TestHolds.HEADER, required = false) @Nullable String hold,
      @RequestHeader(name = FAIL, required = false) @Nullable String fail) {
    return createIn(actor, body, hold, fail);
  }

  /** Outra rota com o mesmo comportamento, para o escopo da chave por rota. */
  @PostMapping("/other-widgets")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = RESOURCE)
  ResponseEntity<?> createOther(
      @AuthenticationPrincipal RequestActor actor,
      @Valid @RequestBody CreateWidget body,
      @RequestHeader(name = TestHolds.HEADER, required = false) @Nullable String hold) {
    return createIn(actor, body, hold, null);
  }

  /** Efeito sem criação: marca o widget como cancelado. Sem corpo. */
  @PostMapping("/widgets/{id}/cancel")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = RESOURCE)
  ResponseEntity<?> cancel(@AuthenticationPrincipal RequestActor actor, @PathVariable UUID id) {
    BUSINESS_CALLS.incrementAndGet();
    WidgetView view =
        tenants.call(
            actor.scope(),
            status -> {
              if (!widgets.cancel(id)) {
                throw new DomainException(
                    ErrorStatus.NOT_FOUND, "not_found", "Recurso não encontrado.");
              }
              return widgets
                  .find(id)
                  .map(found -> new WidgetView(found.id(), found.label(), found.canceled()))
                  .orElseThrow();
            });
    return ResponseEntity.ok(view);
  }

  /**
   * Métodos sem idempotência na mesma anotação: {@code GET}, {@code PUT} e {@code DELETE} ignoram o
   * cabeçalho. Cria um widget no {@code PUT}, para o escopo da chave por método.
   */
  @RequestMapping(
      path = "/widgets/any-method",
      method = {RequestMethod.GET, RequestMethod.PUT, RequestMethod.DELETE})
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = RESOURCE)
  ResponseEntity<?> anyMethod(
      @AuthenticationPrincipal RequestActor actor,
      @RequestHeader(name = TestHolds.HEADER, required = false) @Nullable String hold) {
    return createIn(actor, new CreateWidget("any-method", null), hold, null);
  }

  private ResponseEntity<?> createIn(
      RequestActor actor, CreateWidget body, @Nullable String hold, @Nullable String fail) {
    BUSINESS_CALLS.incrementAndGet();
    TenantScope scope = actor.scope();
    UUID account = scope.accountId();
    if (account == null) {
      throw new DomainException(
          ErrorStatus.UNPROCESSABLE_CONTENT,
          ErrorCodes.VALIDATION_FAILED,
          "Um ou mais campos são inválidos.",
          List.of(new FieldViolation("account_id", "required")),
          null);
    }
    UUID id = ids.next();
    tenants.run(
        scope,
        status -> {
          widgets.insert(
              id,
              scope.organizationId(),
              account,
              scope.environment(),
              body.label(),
              clock.instant());
          if ("at-commit".equals(fail)) {
            widgets.armCommitBomb(scope.organizationId(), account, scope.environment());
          }
          if ("before-commit".equals(fail)) {
            TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                  @Override
                  public void beforeCommit(boolean readOnly) {
                    throw new IllegalStateException("failure after the record was written");
                  }
                });
          }
          if (hold != null) {
            holds.reached(hold);
          }
        });
    byte[] secret = new byte[32];
    RANDOM.nextBytes(secret);
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(new WidgetCreated(id, body.label(), HexFormat.of().formatHex(secret)));
  }

  /** Leitor da repetição: relê o widget no escopo do ator, sem o segredo. */
  static ReplayReader replayReader(WidgetRepository widgets) {
    return new ReplayReader() {
      @Override
      public String resource() {
        return RESOURCE;
      }

      @Override
      public java.util.Optional<?> read(UUID id) {
        return widgets
            .find(id)
            .map(found -> new WidgetView(found.id(), found.label(), found.canceled()));
      }
    };
  }
}
