package io.github.okeimind.audit;

/** Tipo do ator de um evento, com o valor gravado em {@code actor_type}. */
public enum ActorType {
  CREDENTIAL("credential"),
  PANEL_USER("panel_user"),
  SUPPORT_SESSION("support_session"),
  OPERATOR("operator"),
  SIGNER("signer"),
  /** A própria plataforma, aceita só nos tipos de evento automáticos. */
  PLATFORM("platform");

  private final String value;

  ActorType(String value) {
    this.value = value;
  }

  /** Valor gravado no banco e no evento. */
  public String value() {
    return value;
  }
}
