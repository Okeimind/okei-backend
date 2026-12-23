package archfixtures.opstool.audit;

public record AuditActor(ActorType type, String id) {

  public static AuditActor operator(String id) {
    return new AuditActor(ActorType.OPERATOR, id);
  }

  public static AuditActor platform(String component) {
    return new AuditActor(ActorType.PLATFORM, component);
  }
}
