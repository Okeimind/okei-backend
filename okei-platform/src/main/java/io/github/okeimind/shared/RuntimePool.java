package io.github.okeimind.shared;

import com.zaxxer.hikari.HikariDataSource;
import java.util.Objects;

/**
 * Um pool do processo, para a conferência da subida ({@link DatabaseTimeoutsCheck}). O pool fica
 * visível só neste pacote: quem recebe a instância não consegue conectar por ela.
 */
public final class RuntimePool {

  private final String name;
  private final RoleDatabase database;
  private final HikariDataSource pool;
  private final String connectProperty;
  private final String socketProperty;
  private final String loginProperty;
  private final String validationProperty;

  private RuntimePool(
      String name,
      RoleDatabase database,
      HikariDataSource pool,
      String connectProperty,
      String socketProperty,
      String loginProperty,
      String validationProperty) {
    this.name = Objects.requireNonNull(name, "name");
    this.database = Objects.requireNonNull(database, "database");
    this.pool = Objects.requireNonNull(pool, "pool");
    this.connectProperty = connectProperty;
    this.socketProperty = socketProperty;
    this.loginProperty = loginProperty;
    this.validationProperty = validationProperty;
  }

  /**
   * Um pool fora de {@code spring.datasource}, com os prazos lidos de {@code prefix} por {@link
   * PoolTimeouts}.
   *
   * @param name nome do pool nas mensagens
   */
  public static RuntimePool of(
      String name, RoleDatabase database, String prefix, HikariDataSource pool) {
    return new RuntimePool(
        name,
        database,
        pool,
        prefix + "connect-timeout",
        prefix + "socket-timeout",
        prefix + "login-timeout",
        prefix + "validation-timeout");
  }

  /** O pool de {@code spring.datasource}. */
  static RuntimePool main(HikariDataSource pool) {
    String prefix = "spring.datasource.hikari.data-source-properties.";
    return new RuntimePool(
        "main",
        RoleDatabase.MAIN,
        pool,
        prefix + PoolTimeouts.CONNECT,
        prefix + PoolTimeouts.SOCKET,
        prefix + PoolTimeouts.LOGIN,
        "spring.datasource.hikari.validation-timeout");
  }

  String name() {
    return name;
  }

  RoleDatabase database() {
    return database;
  }

  HikariDataSource pool() {
    return pool;
  }

  String connectProperty() {
    return connectProperty;
  }

  String socketProperty() {
    return socketProperty;
  }

  String loginProperty() {
    return loginProperty;
  }

  String validationProperty() {
    return validationProperty;
  }

  @Override
  public String toString() {
    return "RuntimePool[" + name + "]";
  }
}
