package archfixtures.catalogswap.audit.internal;

/** Imita a única implementação permitida. */
final class StandardEventCatalog implements AuditEventCatalog {
  @Override
  public boolean known(String type) {
    return true;
  }
}
