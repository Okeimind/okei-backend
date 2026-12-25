package io.github.okeimind.shared;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Papéis de que cada papel do banco principal e do keystore é membro, direto, e os atributos que
 * ele deve ter. É a lista única do código: a conferência das migrações de papel repete, em SQL, a
 * linha de cada papel, e o build recusa uma diferença entre as duas; a conferência da subida
 * ({@link DatabaseRoleStartupCheck}) lê daqui.
 *
 * <p>Uma filiação fora da lista dá ao papel o que o outro tem: um papel de runtime membro do {@code
 * app_migrator} assume o dono das tabelas e tira a RLS forçada.
 */
public final class ExpectedRoleMemberships {

  /**
   * Papel de runtime conecta; papel dono possui tabelas ou funções e só o administrador o assume.
   */
  private enum Kind {
    RUNTIME,
    OWNER
  }

  private record Role(
      String name, RoleDatabase database, Kind kind, Set<String> attributes, Set<String> memberOf) {

    static Role runtime(String name, RoleDatabase database, String... memberOf) {
      return new Role(name, database, Kind.RUNTIME, Set.of("LOGIN"), Set.of(memberOf));
    }

    static Role owner(String name, RoleDatabase database, String... attributes) {
      return new Role(name, database, Kind.OWNER, Set.of(attributes), Set.of());
    }
  }

  private static final Map<String, Role> BY_ROLE =
      Stream.of(
              Role.owner("app_migrator", RoleDatabase.MAIN, "LOGIN"),
              Role.runtime("app_api", RoleDatabase.MAIN),
              Role.runtime("app_worker", RoleDatabase.MAIN),
              Role.runtime("app_seal", RoleDatabase.MAIN),
              Role.runtime("app_validator", RoleDatabase.MAIN),
              Role.owner("app_bootstrap", RoleDatabase.MAIN, "BYPASSRLS"),
              Role.owner("app_queue", RoleDatabase.MAIN),
              Role.runtime("app_ops", RoleDatabase.MAIN),
              Role.owner("ks_migrator", RoleDatabase.KEYSTORE, "LOGIN"),
              Role.runtime("ks_app", RoleDatabase.KEYSTORE),
              // Concedido pela migração do ciclo de WAL do keystore, para o CHECKPOINT.
              Role.runtime("ks_maintainer", RoleDatabase.KEYSTORE, "pg_checkpoint"))
          .collect(Collectors.toUnmodifiableMap(Role::name, Function.identity()));

  private static final Map<String, Set<String>> MEMBERSHIPS =
      BY_ROLE.values().stream().collect(Collectors.toUnmodifiableMap(Role::name, Role::memberOf));

  private ExpectedRoleMemberships() {}

  /** Lista inteira das filiações, por papel. */
  public static Map<String, Set<String>> all() {
    return MEMBERSHIPS;
  }

  /**
   * Papéis de que {@code role} deve ser membro, vazio se nenhum.
   *
   * @throws IllegalArgumentException se o papel não está na lista
   */
  public static Set<String> of(String role) {
    return known(role).memberOf();
  }

  /**
   * Os atributos entre {@code LOGIN}, {@code SUPERUSER}, {@code BYPASSRLS}, {@code REPLICATION},
   * {@code CREATEROLE} e {@code CREATEDB} que {@code role} deve ter. Todo papel de runtime tem só o
   * {@code LOGIN}.
   *
   * @throws IllegalArgumentException se o papel não está na lista
   */
  public static Set<String> attributesOf(String role) {
    return known(role).attributes();
  }

  /** Papéis com que os processos conectam em {@code database}. */
  public static Set<String> runtimeRoles(RoleDatabase database) {
    return names(database, Kind.RUNTIME);
  }

  /** Papéis de {@code database} que possuem tabelas ou funções. */
  public static Set<String> ownerRoles(RoleDatabase database) {
    return names(database, Kind.OWNER);
  }

  private static Set<String> names(RoleDatabase database, Kind kind) {
    return BY_ROLE.values().stream()
        .filter(role -> role.database() == database && role.kind() == kind)
        .map(Role::name)
        .collect(Collectors.toUnmodifiableSet());
  }

  private static Role known(String role) {
    Role known = BY_ROLE.get(role);
    if (known == null) {
      throw new IllegalArgumentException("role without a list of expected memberships: " + role);
    }
    return known;
  }
}
