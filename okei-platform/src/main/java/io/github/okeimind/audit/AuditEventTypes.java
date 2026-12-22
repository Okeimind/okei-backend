package io.github.okeimind.audit;

/**
 * Nomes dos tipos de evento do catálogo, no formato {@code <área>.<ação>}, em inglês e no
 * particípio. O código de negócio usa estas constantes, nunca o texto literal. O tipo no outbox de
 * webhooks é o mesmo da trilha.
 */
public final class AuditEventTypes {

  // Envelope e signatário

  public static final String ENVELOPE_CREATED = "envelope.created";
  public static final String SIGNER_ADDED = "signer.added";
  public static final String ENVELOPE_SENT = "envelope.sent";
  public static final String ENVELOPE_VIEWED = "envelope.viewed";
  public static final String OTP_SENT = "otp.sent";
  public static final String OTP_ATTEMPTED = "otp.attempted";
  public static final String OTP_BLOCKED = "otp.blocked";
  public static final String SIGNER_CONSENTED = "signer.consented";
  public static final String EVIDENCE_DATA_COLLECTED = "evidence.data_collected";
  public static final String EVIDENCE_IMAGE_COLLECTED = "evidence.image_collected";
  public static final String SIGNER_SIGNED = "signer.signed";
  public static final String SIGNER_REFUSED = "signer.refused";
  public static final String ENVELOPE_CANCELED = "envelope.canceled";
  public static final String SIGNER_CONTACT_UPDATED = "signer.contact_updated";
  public static final String SIGNER_LINK_REISSUED = "signer.link_reissued";
  public static final String SIGNER_REMINDED = "signer.reminded";
  public static final String DOCUMENT_DOWNLOADED = "document.downloaded";
  public static final String DOCUMENT_SEALED = "document.sealed";
  public static final String ENVELOPE_EXPIRED = "envelope.expired";
  public static final String ENVELOPE_FINALIZED = "envelope.finalized";
  public static final String SIGNER_KEY_DESTROYED = "signer.key_destroyed";

  // Titular, expurgo e checkpoint

  public static final String SUBJECT_REQUEST_RECEIVED = "subject_request.received";
  public static final String SUBJECT_REQUEST_DECIDED = "subject_request.decided";
  public static final String RETENTION_PURGED = "retention.purged";
  public static final String AUDIT_CHECKPOINT_CREATED = "audit.checkpoint_created";

  // Credencial, conta, organização, painel e suporte

  public static final String CREDENTIAL_CREATED = "credential.created";
  public static final String CREDENTIAL_ROTATED = "credential.rotated";
  public static final String CREDENTIAL_REVOKED = "credential.revoked";
  public static final String CREDENTIAL_NOT_FOUND_SUMMARY = "credential.not_found_summary";
  public static final String CREDENTIAL_USAGE_SUMMARY = "credential.usage_summary";
  public static final String ACCOUNT_CREATED = "account.created";
  public static final String ACCOUNT_UPDATED = "account.updated";
  public static final String ACCOUNT_DEACTIVATED = "account.deactivated";
  public static final String ORGANIZATION_CREATED = "organization.created";
  public static final String ORGANIZATION_DEACTIVATED = "organization.deactivated";
  public static final String ORGANIZATION_REACTIVATED = "organization.reactivated";
  public static final String PANEL_USER_SIGNED_IN = "panel_user.signed_in";
  public static final String SUPPORT_SESSION_OPENED = "support_session.opened";
  public static final String SUPPORT_SESSION_CLOSED = "support_session.closed";

  private AuditEventTypes() {}
}
