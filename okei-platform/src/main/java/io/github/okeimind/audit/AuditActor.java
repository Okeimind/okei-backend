package io.github.okeimind.audit;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Ator real de uma execução, declarado no {@link ActorContext} por quem autentica ou dispara o
 * trabalho, nunca passado ao {@code append}.
 *
 * <p>{@code homeAccountId} é a conta do próprio ator, quando ele tem uma: a da credencial de conta
 * e a do signatário. A credencial de organização, o operador, a sessão de suporte e o usuário do
 * painel não têm conta própria, e o evento que eles gravam numa conta leva {@code on_behalf_of}. A
 * plataforma nunca age em nome de uma conta.
 *
 * <p>O {@link #toString()} não mostra identificadores.
 *
 * @param type tipo do ator
 * @param id identificador do ator: o uuid em texto, ou o nome do componente na plataforma
 * @param homeAccountId conta do próprio ator, ou nulo
 */
public record AuditActor(ActorType type, String id, @Nullable UUID homeAccountId) {

  /** Nome do componente da plataforma, como {@code expiration-job}. */
  private static final Pattern COMPONENT = Pattern.compile("[a-z][a-z0-9-]{0,62}");

  public AuditActor {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(id, "id");
    if (type == ActorType.PLATFORM) {
      if (!COMPONENT.matcher(id).matches() || homeAccountId != null) {
        throw new IllegalArgumentException("invalid platform actor");
      }
    } else {
      UUID parsed = parseUuid(id);
      if (parsed == null || !parsed.toString().equals(id)) {
        throw new IllegalArgumentException("actor id must be a lowercase uuid");
      }
      boolean needsHome = type == ActorType.SIGNER;
      boolean mayHaveHome = needsHome || type == ActorType.CREDENTIAL;
      if (needsHome && homeAccountId == null || !mayHaveHome && homeAccountId != null) {
        throw new IllegalArgumentException("invalid home account for the actor type");
      }
    }
  }

  /** Credencial de API; {@code accountId} é nulo na credencial de organização. */
  public static AuditActor credential(UUID credentialId, @Nullable UUID accountId) {
    return new AuditActor(ActorType.CREDENTIAL, credentialId.toString(), accountId);
  }

  public static AuditActor panelUser(UUID userId) {
    return new AuditActor(ActorType.PANEL_USER, userId.toString(), null);
  }

  public static AuditActor supportSession(UUID sessionId) {
    return new AuditActor(ActorType.SUPPORT_SESSION, sessionId.toString(), null);
  }

  public static AuditActor operator(UUID operatorId) {
    return new AuditActor(ActorType.OPERATOR, operatorId.toString(), null);
  }

  /** Signatário, na conta do envelope que ele assina. */
  public static AuditActor signer(UUID signerId, UUID accountId) {
    return new AuditActor(ActorType.SIGNER, signerId.toString(), accountId);
  }

  /** Componente da plataforma, como {@code expiration-job}. */
  public static AuditActor platform(String component) {
    return new AuditActor(ActorType.PLATFORM, component, null);
  }

  /**
   * Conta em nome da qual o ator age num evento gravado em {@code eventAccountId}: a própria conta
   * do evento quando ela não é a do ator, e nulo quando é a dele, quando o evento não tem conta ou
   * quando o ator é a plataforma.
   */
  public @Nullable UUID onBehalfOf(@Nullable UUID eventAccountId) {
    if (eventAccountId == null || type == ActorType.PLATFORM) {
      return null;
    }
    return eventAccountId.equals(homeAccountId) ? null : eventAccountId;
  }

  @Override
  public String toString() {
    return "AuditActor[redacted]";
  }

  private static @Nullable UUID parseUuid(String value) {
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
