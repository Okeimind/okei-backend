package io.github.okeimind.envelopes.internal;

import static io.github.okeimind.envelopes.internal.JdbcFailures.guarded;

import io.github.okeimind.envelopes.internal.EnvelopeRows.NewSigningLink;
import io.github.okeimind.envelopes.internal.EnvelopeRows.NewSigningSession;
import io.github.okeimind.envelopes.state.SigningLinkStatus;
import io.github.okeimind.envelopes.state.StateMachines;
import io.github.okeimind.shared.DatabaseTime;
import io.github.okeimind.tenancy.TenantScoped;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Gravação e mudança de estado de {@code signing_link} e gravação de {@code signing_session}, no
 * contexto de tenant aberto pelo {@code TenantContext}. O banco guarda só o hash do token e da
 * sessão; nenhum método lê os hashes. Toda falha do JDBC sai como {@code TableAccessException}.
 */
public class SigningLinkRepository implements TenantScoped {

  private final JdbcTemplate jdbc;

  public SigningLinkRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  /** Grava o link em {@code active}. */
  public void insertLink(NewSigningLink link) {
    guarded(
        "signing_link",
        "insert",
        () ->
            jdbc.update(
                "INSERT INTO public.signing_link (id, signer_id, organization_id, account_id,"
                    + " environment, token_sha256, origin, status, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                link.id(),
                link.signerId(),
                link.tenant().organizationId(),
                link.tenant().accountId(),
                link.tenant().environment(),
                link.tokenSha256(),
                link.origin(),
                SigningLinkStatus.ACTIVE.value(),
                DatabaseTime.toColumn(link.createdAt())));
  }

  /** Muda o estado do link, se ele ainda está em {@code from}. */
  public boolean changeLinkStatus(UUID id, SigningLinkStatus from, SigningLinkStatus to) {
    StateMachines.SIGNING_LINK.requireAllowed(from, to);
    return guarded(
            "signing_link",
            "update",
            () ->
                jdbc.update(
                    "UPDATE public.signing_link SET status = ? WHERE id = ? AND status = ?",
                    to.value(),
                    id,
                    from.value()))
        == 1;
  }

  /** Grava a sessão da página do signatário. */
  public void insertSession(NewSigningSession session) {
    guarded(
        "signing_session",
        "insert",
        () ->
            jdbc.update(
                "INSERT INTO public.signing_session (id, signing_link_id, organization_id,"
                    + " account_id, environment, session_sha256, expires_at, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                session.id(),
                session.signingLinkId(),
                session.tenant().organizationId(),
                session.tenant().accountId(),
                session.tenant().environment(),
                session.sessionSha256(),
                DatabaseTime.toColumn(session.expiresAt()),
                DatabaseTime.toColumn(session.createdAt())));
  }
}
