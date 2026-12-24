package archfixtures.opstool.audit;

public interface AuditTrail {

  void append(String scope, String type);
}
