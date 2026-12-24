package io.github.okeimind.shared;

import java.util.Map;
import java.util.Set;

/**
 * Papéis de que cada papel do banco principal e do keystore é membro, direto. É a lista única do
 * código: a conferência de filiação das migrações de papel repete, em SQL, a linha de cada papel, e
 * o build recusa uma diferença entre as duas.
 *
 * <p>Uma filiação fora da lista dá ao papel o que o outro tem: um papel de runtime membro do {@code
 * app_migrator} assume o dono das tabelas e tira a RLS forçada.
 */
public final class ExpectedRoleMemberships {

  private static final Map<String, Set<String>> BY_ROLE =
      Map.ofEntries(
          Map.entry("app_migrator", Set.of()),
          Map.entry("app_api", Set.of()),
          Map.entry("app_worker", Set.of()),
          Map.entry("app_seal", Set.of()),
          Map.entry("app_validator", Set.of()),
          Map.entry("app_bootstrap", Set.of()),
          Map.entry("app_queue", Set.of()),
          Map.entry("app_ops", Set.of()),
          Map.entry("ks_migrator", Set.of()),
          Map.entry("ks_app", Set.of()),
          // Concedido pela migração do ciclo de WAL do keystore, para o CHECKPOINT.
          Map.entry("ks_maintainer", Set.of("pg_checkpoint")));

  private ExpectedRoleMemberships() {}

  /** Lista inteira, por papel. */
  public static Map<String, Set<String>> all() {
    return BY_ROLE;
  }

  /**
   * Papéis de que {@code role} deve ser membro, vazio se nenhum.
   *
   * @throws IllegalArgumentException se o papel não está na lista
   */
  public static Set<String> of(String role) {
    Set<String> memberOf = BY_ROLE.get(role);
    if (memberOf == null) {
      throw new IllegalArgumentException("role without a list of expected memberships: " + role);
    }
    return memberOf;
  }
}
