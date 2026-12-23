package archfixtures.catalogswap.audit.internal;

/** Imita a interface interna do catálogo da trilha. */
interface AuditEventCatalog {
  boolean known(String type);
}
