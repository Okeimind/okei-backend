package archfixtures.catalogswap.audit.internal;

/** Isca: outro catálogo no mesmo pacote, que aceitaria qualquer tipo. */
final class PermissiveCatalog implements AuditEventCatalog {
  @Override
  public boolean known(String type) {
    return true;
  }
}
