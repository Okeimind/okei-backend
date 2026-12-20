package io.github.okeimind.audit;

import java.util.Objects;
import java.util.UUID;

/**
 * Escopo de uma cadeia da trilha: o tipo e o id. A cadeia é chaveada por ambiente, tipo e id; o
 * ambiente vem do contexto de tenant da transação, nunca do escopo.
 *
 * <ul>
 *   <li>{@link Type#ENVELOPE}: a trilha de um envelope, na conta do envelope;
 *   <li>{@link Type#ACCOUNT}: a trilha da conta, com o id da conta;
 *   <li>{@link Type#ORGANIZATION}: a trilha da organização num ambiente, com o id da organização.
 * </ul>
 *
 * <p>{@link #opaque()} é a forma que entra no hash e no log: o tipo e o id, sem dado de tenant além
 * do próprio id.
 */
public record AuditScope(Type type, UUID id) {

  /** Tipo de escopo, com o valor gravado em {@code scope_type}. */
  public enum Type {
    ENVELOPE("envelope"),
    ACCOUNT("account"),
    ORGANIZATION("organization");

    private final String value;

    Type(String value) {
      this.value = value;
    }

    /** Valor gravado no banco e no evento. */
    public String value() {
      return value;
    }
  }

  public AuditScope {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(id, "id");
  }

  public static AuditScope envelope(UUID envelopeId) {
    return new AuditScope(Type.ENVELOPE, envelopeId);
  }

  public static AuditScope account(UUID accountId) {
    return new AuditScope(Type.ACCOUNT, accountId);
  }

  public static AuditScope organization(UUID organizationId) {
    return new AuditScope(Type.ORGANIZATION, organizationId);
  }

  /** Tipo e id, como {@code envelope:<id>}. */
  public String opaque() {
    return type.value() + ":" + id;
  }
}
