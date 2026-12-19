package io.github.okeimind.audit.internal;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.shared.Jcs;
import io.github.okeimind.tenancy.TenantScoped;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Cabeças e eventos da trilha, em {@code audit_chain} e {@code audit_event}. Roda no contexto de
 * tenant da transação: a RLS mostra só as cabeças e os eventos do escopo aberto.
 */
public class AuditChainRepository implements TenantScoped {

  /** Cabeça de uma cadeia, travada pela transação. */
  public record Head(
      UUID organizationId, @Nullable UUID accountId, long lastSeq, @Nullable String lastHash) {}

  private final JdbcTemplate jdbc;

  public AuditChainRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  /** Trava a cabeça do escopo no ambiente, se o contexto a enxerga. */
  public Optional<Head> lockHead(String environment, AuditScope scope) {
    List<Head> heads =
        jdbc.query(
            "SELECT organization_id, account_id, last_seq, last_hash FROM public.audit_chain"
                + " WHERE environment = ? AND scope_type = ? AND scope_id = ? FOR UPDATE",
            (row, index) ->
                new Head(
                    row.getObject(1, UUID.class),
                    row.getObject(2, UUID.class),
                    row.getLong(3),
                    row.getString(4)),
            environment,
            scope.type().value(),
            scope.id());
    return heads.stream().findFirst();
  }

  /** Cria a cabeça vazia do escopo. */
  public void insertHead(
      String environment, AuditScope scope, UUID organizationId, @Nullable UUID accountId) {
    jdbc.update(
        "INSERT INTO public.audit_chain (environment, scope_type, scope_id, organization_id,"
            + " account_id) VALUES (?, ?, ?, ?, ?)",
        environment,
        scope.type().value(),
        scope.id(),
        organizationId,
        accountId);
  }

  /**
   * Adia para o {@code COMMIT} a conferência de que a cabeça alcançou o evento. Sem isso, um {@code
   * SET CONSTRAINTS ALL IMMEDIATE} de quem chama faria a conferência rodar no fim do {@code
   * INSERT}, antes de a cabeça avançar, e o append legítimo seria recusado.
   */
  public void deferHeadCheck() {
    jdbc.execute("SET CONSTRAINTS public.audit_event_head_covers DEFERRED");
  }

  /** Grava o evento com o hash calculado. */
  public void insertEvent(HashedEvent event, String hash) {
    jdbc.update(
        "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq, organization_id,"
            + " account_id, prev_hash, hash, event_type, occurred_at, actor_type, actor_id,"
            + " on_behalf_of, payload)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)",
        event.environment(),
        event.scope().type().value(),
        event.scope().id(),
        event.seq(),
        event.organizationId(),
        event.accountId(),
        event.prevHash(),
        hash,
        event.type(),
        Timestamp.from(event.occurredAt()),
        event.actorType().value(),
        event.actorId(),
        event.onBehalfOf(),
        Jcs.canonicalString(event.data()));
  }

  /** Avança a cabeça para o evento gravado; devolve as linhas alteradas. */
  public int advanceHead(String environment, AuditScope scope, long seq, String hash) {
    return jdbc.update(
        "UPDATE public.audit_chain SET last_seq = ?, last_hash = ?"
            + " WHERE environment = ? AND scope_type = ? AND scope_id = ?",
        seq,
        hash,
        environment,
        scope.type().value(),
        scope.id());
  }
}
