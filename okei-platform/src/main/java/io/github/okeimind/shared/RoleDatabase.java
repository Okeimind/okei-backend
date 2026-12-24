package io.github.okeimind.shared;

/** Os dois bancos em que a aplicação conecta, cada um com os papéis e o administrador dele. */
public enum RoleDatabase {
  MAIN("main database", "okei.database.migration-role"),
  KEYSTORE("keystore", "okei.keystore.migration-role");

  private final String title;
  private final String migrationRoleProperty;

  RoleDatabase(String title, String migrationRoleProperty) {
    this.title = title;
    this.migrationRoleProperty = migrationRoleProperty;
  }

  /** Nome do banco nas mensagens. */
  String title() {
    return title;
  }

  /** Propriedade com o nome do papel que aplica as migrações deste banco. */
  public String migrationRoleProperty() {
    return migrationRoleProperty;
  }
}
