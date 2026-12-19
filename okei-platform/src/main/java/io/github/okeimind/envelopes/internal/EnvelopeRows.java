package io.github.okeimind.envelopes.internal;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Linhas novas das tabelas do envelope, com os valores que a criação grava. */
public final class EnvelopeRows {

  private EnvelopeRows() {}

  /** Colunas de tenant, copiadas da conta. */
  public record Tenant(UUID organizationId, UUID accountId, String environment) {
    public Tenant {
      Objects.requireNonNull(organizationId, "organizationId");
      Objects.requireNonNull(accountId, "accountId");
      Objects.requireNonNull(environment, "environment");
    }
  }

  /**
   * Envelope novo, sempre em {@code in_progress}, com {@code status_changed_at} igual à criação.
   */
  public record NewEnvelope(
      UUID id,
      Tenant tenant,
      @Nullable String externalReference,
      String signingOrder,
      @Nullable Instant deadlineAt,
      boolean allowsRefusal,
      String otpMoment,
      Instant createdAt,
      @Nullable Instant retentionUntil,
      @Nullable Instant imageRetentionUntil) {}

  /** Documento novo, em {@code pending}. */
  public record NewDocument(
      UUID id,
      UUID envelopeId,
      Tenant tenant,
      int position,
      @Nullable String name,
      UUID fileId,
      byte[] sha256Original,
      String storageKeyOriginal) {}

  /** Signatário novo, em {@code pending}. Contato só cifrado e mascarado. */
  public record NewSigner(
      UUID id,
      UUID envelopeId,
      Tenant tenant,
      @Nullable String externalReference,
      String role,
      int signingPosition,
      String requiredEvidenceJson,
      boolean otpRequired,
      String notificationsJson,
      UUID keyRef,
      byte @Nullable [] nameEnc,
      byte @Nullable [] emailEnc,
      byte @Nullable [] phoneEnc,
      @Nullable String emailMasked,
      @Nullable String phoneMasked,
      Instant createdAt) {}

  /** Campo de assinatura novo. */
  public record NewSignatureField(
      UUID id,
      UUID documentId,
      UUID signerId,
      Tenant tenant,
      int page,
      double x,
      double y,
      double width,
      double height) {}

  /** Link novo, em {@code active}. O banco guarda só o hash do token. */
  public record NewSigningLink(
      UUID id,
      UUID signerId,
      Tenant tenant,
      byte[] tokenSha256,
      String origin,
      Instant createdAt) {}

  /** Sessão nova da página do signatário. O banco guarda só o hash da sessão. */
  public record NewSigningSession(
      UUID id,
      UUID signingLinkId,
      Tenant tenant,
      byte[] sessionSha256,
      Instant expiresAt,
      Instant createdAt) {}
}
