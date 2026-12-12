package io.github.okeimind.envelopes.internal;

import static io.github.okeimind.envelopes.internal.JdbcFailures.guarded;

import io.github.okeimind.envelopes.internal.EnvelopeRows.NewDocument;
import io.github.okeimind.envelopes.internal.EnvelopeRows.NewEnvelope;
import io.github.okeimind.envelopes.internal.EnvelopeRows.NewSignatureField;
import io.github.okeimind.envelopes.internal.EnvelopeRows.NewSigner;
import io.github.okeimind.envelopes.state.DocumentStatus;
import io.github.okeimind.envelopes.state.EnvelopeStatus;
import io.github.okeimind.envelopes.state.SignerStatus;
import io.github.okeimind.envelopes.state.StateMachines;
import io.github.okeimind.shared.DatabaseTime;
import io.github.okeimind.tenancy.TenantScoped;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Gravação e mudança de estado de {@code envelope}, {@code document}, {@code signer} e {@code
 * signature_field}, no contexto de tenant aberto pelo {@code TenantContext}.
 *
 * <p>A mudança de estado confere a máquina antes do {@code UPDATE} e grava só se a linha ainda está
 * no estado de origem; o banco repete a conferência no gatilho. Os instantes vêm do {@code Clock}
 * do chamador, truncados no microssegundo. Toda falha do JDBC sai como {@code
 * TableAccessException}, só com a tabela, a operação e o SQLSTATE.
 */
public class EnvelopeRepository implements TenantScoped {

  private final JdbcTemplate jdbc;

  public EnvelopeRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  /** Grava o envelope em {@code in_progress}, com a versão 1. */
  public void insertEnvelope(NewEnvelope envelope) {
    guarded(
        "envelope",
        "insert",
        () ->
            jdbc.update(
                "INSERT INTO public.envelope (id, organization_id, account_id, environment,"
                    + " external_reference, signing_order, deadline_at, allows_refusal,"
                    + " otp_moment, status, created_at, status_changed_at, retention_until,"
                    + " image_retention_until, version)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)",
                envelope.id(),
                envelope.tenant().organizationId(),
                envelope.tenant().accountId(),
                envelope.tenant().environment(),
                envelope.externalReference(),
                envelope.signingOrder(),
                column(envelope.deadlineAt()),
                envelope.allowsRefusal(),
                envelope.otpMoment(),
                EnvelopeStatus.IN_PROGRESS.value(),
                DatabaseTime.toColumn(envelope.createdAt()),
                DatabaseTime.toColumn(envelope.createdAt()),
                column(envelope.retentionUntil()),
                column(envelope.imageRetentionUntil())));
  }

  /** Grava o documento em {@code pending}. Só na transação que criou o envelope. */
  public void insertDocument(NewDocument document) {
    guarded(
        "document",
        "insert",
        () ->
            jdbc.update(
                "INSERT INTO public.document (id, envelope_id, organization_id, account_id,"
                    + " environment, position, name, file_id, sha256_original,"
                    + " storage_key_original, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                document.id(),
                document.envelopeId(),
                document.tenant().organizationId(),
                document.tenant().accountId(),
                document.tenant().environment(),
                document.position(),
                document.name(),
                document.fileId(),
                document.sha256Original(),
                document.storageKeyOriginal(),
                DocumentStatus.PENDING.value()));
  }

  /** Grava o signatário em {@code pending}. Só na transação que criou o envelope. */
  public void insertSigner(NewSigner signer) {
    guarded(
        "signer",
        "insert",
        () ->
            jdbc.update(
                "INSERT INTO public.signer (id, envelope_id, organization_id, account_id,"
                    + " environment, external_reference, role, signing_position, status,"
                    + " required_evidence, otp_required, notifications, key_ref, name_enc,"
                    + " email_enc, phone_enc, email_masked, phone_masked, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?::jsonb, ?, ?, ?, ?, ?,"
                    + " ?, ?)",
                statement -> {
                  int i = 1;
                  statement.setObject(i++, signer.id());
                  statement.setObject(i++, signer.envelopeId());
                  statement.setObject(i++, signer.tenant().organizationId());
                  statement.setObject(i++, signer.tenant().accountId());
                  statement.setString(i++, signer.tenant().environment());
                  statement.setString(i++, signer.externalReference());
                  statement.setString(i++, signer.role());
                  statement.setInt(i++, signer.signingPosition());
                  statement.setString(i++, SignerStatus.PENDING.value());
                  statement.setString(i++, signer.requiredEvidenceJson());
                  statement.setBoolean(i++, signer.otpRequired());
                  statement.setString(i++, signer.notificationsJson());
                  statement.setObject(i++, signer.keyRef());
                  bytes(statement, i++, signer.nameEnc());
                  bytes(statement, i++, signer.emailEnc());
                  bytes(statement, i++, signer.phoneEnc());
                  statement.setString(i++, signer.emailMasked());
                  statement.setString(i++, signer.phoneMasked());
                  statement.setObject(i, DatabaseTime.toColumn(signer.createdAt()));
                }));
  }

  /** Grava o campo de assinatura. Só na transação que criou o envelope. */
  public void insertSignatureField(NewSignatureField field) {
    guarded(
        "signature_field",
        "insert",
        () ->
            jdbc.update(
                "INSERT INTO public.signature_field (id, document_id, signer_id, organization_id,"
                    + " account_id, environment, page, x, y, width, height)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                field.id(),
                field.documentId(),
                field.signerId(),
                field.tenant().organizationId(),
                field.tenant().accountId(),
                field.tenant().environment(),
                field.page(),
                field.x(),
                field.y(),
                field.width(),
                field.height()));
  }

  /** Estado do envelope, se o contexto o enxerga. */
  public Optional<EnvelopeStatus> envelopeStatus(UUID id) {
    List<String> rows =
        guarded(
            "envelope",
            "select",
            () ->
                jdbc.queryForList(
                    "SELECT status FROM public.envelope WHERE id = ?", String.class, id));
    return rows.stream().findFirst().map(EnvelopeStatus::fromValue);
  }

  /**
   * Muda o estado do envelope de {@code from} para {@code to} em {@code at}, que vira {@code
   * status_changed_at} e o instante do novo estado. O motivo do cancelamento só vale para {@code
   * canceled}.
   *
   * @return {@code false} se a linha não está mais em {@code from} ou não é visível no contexto
   * @throws io.github.okeimind.envelopes.state.InvalidStateTransitionException se a máquina recusa
   */
  public boolean changeEnvelopeStatus(
      UUID id, EnvelopeStatus from, EnvelopeStatus to, Instant at, @Nullable String cancelReason) {
    StateMachines.ENVELOPE.requireAllowed(from, to);
    if (cancelReason != null && to != EnvelopeStatus.CANCELED) {
      throw new IllegalArgumentException("cancel reason applies only to the canceled status");
    }
    String instantColumn =
        switch (to) {
          case CONCLUDING -> "concluding_at";
          case COMPLETED -> "concluded_at";
          case REFUSED -> "refused_at";
          case EXPIRED -> "expired_at";
          case CANCELED -> "canceled_at";
          case IN_PROGRESS -> throw new IllegalStateException("no transition enters in_progress");
        };
    String sql =
        "UPDATE public.envelope SET status = ?, status_changed_at = ?, "
            + instantColumn
            + " = ?, cancel_reason = ?, version = version + 1 WHERE id = ? AND status = ?";
    return guarded(
            "envelope",
            "update",
            () ->
                jdbc.update(
                    sql,
                    statement -> {
                      statement.setString(1, to.value());
                      statement.setObject(2, DatabaseTime.toColumn(at));
                      statement.setObject(3, DatabaseTime.toColumn(at));
                      statement.setString(4, cancelReason);
                      statement.setObject(5, id);
                      statement.setString(6, from.value());
                    }))
        == 1;
  }

  /** Muda o estado do documento. */
  public boolean changeDocumentStatus(UUID id, DocumentStatus from, DocumentStatus to) {
    StateMachines.DOCUMENT.requireAllowed(from, to);
    return guarded(
            "document",
            "update",
            () ->
                jdbc.update(
                    "UPDATE public.document SET status = ? WHERE id = ? AND status = ?",
                    to.value(),
                    id,
                    from.value()))
        == 1;
  }

  /** Muda o estado do signatário em {@code at}, que vira o instante do novo estado. */
  public boolean changeSignerStatus(UUID id, SignerStatus from, SignerStatus to, Instant at) {
    StateMachines.SIGNER.requireAllowed(from, to);
    String instantColumn =
        switch (to) {
          case VIEWED -> "viewed_at";
          case SIGNED -> "signed_at";
          case REFUSED -> "refused_at";
          case CANCELED -> "canceled_at";
          case PENDING -> throw new IllegalStateException("no transition enters pending");
        };
    String sql =
        "UPDATE public.signer SET status = ?, "
            + instantColumn
            + " = ? WHERE id = ? AND status = ?";
    return guarded(
            "signer",
            "update",
            () -> jdbc.update(sql, to.value(), DatabaseTime.toColumn(at), id, from.value()))
        == 1;
  }

  private static @Nullable Object column(@Nullable Instant instant) {
    return instant == null ? null : DatabaseTime.toColumn(instant);
  }

  private static void bytes(
      java.sql.PreparedStatement statement, int index, byte @Nullable [] value)
      throws java.sql.SQLException {
    if (value == null) {
      statement.setNull(index, Types.BINARY);
    } else {
      statement.setBytes(index, value);
    }
  }
}
