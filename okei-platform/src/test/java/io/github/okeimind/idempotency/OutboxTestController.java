package io.github.okeimind.idempotency;

import static io.github.okeimind.audit.AuditEventTypes.ENVELOPE_CREATED;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.webhooks.OutboxPayload;
import io.github.okeimind.webhooks.OutboxWriter;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Controller só de teste, em {@code /v1/test/outbox}: um {@code POST} idempotente que cria um
 * envelope, a cabeça da trilha, o {@code envelope.created} na trilha e no outbox, tudo na transação
 * da idempotência. {@code X-Test-Fail: at-commit} faz a transação falhar no commit.
 */
@TestComponent
@RestController
@RequestMapping("/v1/test/outbox")
class OutboxTestController {

  static final String RESOURCE = "test_outbox_envelope";

  /** Vezes que o corpo do método rodou. */
  static final AtomicInteger BUSINESS_CALLS = new AtomicInteger();

  private final TenantContext tenants;
  private final AuditTrail trail;
  private final OutboxWriter outbox;
  private final WidgetRepository widgets;
  private final UuidV7Generator ids;
  private final JdbcTemplate jdbc;

  OutboxTestController(
      TenantContext tenants,
      AuditTrail trail,
      OutboxWriter outbox,
      WidgetRepository widgets,
      UuidV7Generator ids,
      DataSource dataSource) {
    this.tenants = tenants;
    this.trail = trail;
    this.outbox = outbox;
    this.widgets = widgets;
    this.ids = ids;
    this.jdbc = new JdbcTemplate(dataSource);
  }

  /** Envelope criado, como a criação e a repetição o mostram. */
  record EnvelopeCreated(UUID id) implements IdempotentResource {}

  @PostMapping("/envelopes")
  @PreAuthorize("hasAuthority('SCOPE_envelopes:write')")
  @Idempotent(resource = RESOURCE)
  ResponseEntity<?> create(
      @AuthenticationPrincipal RequestActor actor,
      @RequestHeader(name = IdempotencyTestController.FAIL, required = false)
          @Nullable String fail) {
    BUSINESS_CALLS.incrementAndGet();
    TenantScope scope = actor.scope();
    UUID account = scope.accountId();
    UUID id = ids.next();
    tenants.run(
        scope,
        status ->
            ActorContext.run(
                AuditActor.credential(actor.credentialId(), account),
                () -> {
                  jdbc.update(
                      "INSERT INTO public.envelope (id, organization_id, account_id, environment,"
                          + " signing_order, allows_refusal, otp_moment, status, created_at,"
                          + " status_changed_at, version) VALUES (?, ?, ?, ?, 'parallel', true,"
                          + " 'before_signing', 'in_progress', now(), now(), 1)",
                      id,
                      scope.organizationId(),
                      account,
                      scope.environment());
                  trail.startChain(AuditScope.envelope(id));
                  AppendedEvent created =
                      trail.append(AuditScope.envelope(id), ENVELOPE_CREATED, Map.of());
                  outbox.outbox(
                      created, OutboxPayload.empty().envelopeReference(null).status("in_progress"));
                  if ("at-commit".equals(fail) && account != null) {
                    widgets.armCommitBomb(scope.organizationId(), account, scope.environment());
                  }
                }));
    return ResponseEntity.status(HttpStatus.CREATED).body(new EnvelopeCreated(id));
  }

  /** Leitor da repetição: relê o envelope no escopo do ator. */
  static ReplayReader replayReader(DataSource dataSource) {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    return new ReplayReader() {
      @Override
      public String resource() {
        return RESOURCE;
      }

      @Override
      public Optional<?> read(UUID id) {
        return jdbc
            .query(
                "SELECT id FROM public.envelope WHERE id = ?",
                (row, index) -> new EnvelopeCreated(row.getObject(1, UUID.class)),
                id)
            .stream()
            .findFirst();
      }
    };
  }
}
