package io.github.okeimind.privacy;

import io.github.okeimind.privacy.internal.keys.WormTombstones;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * União das lápides das três fontes ({@code signer_key_tombstone} do principal, {@code
 * tombstone_log} do keystore e {@code tombstones/} da WORM), a operação de completar que o runbook
 * de restauração chama.
 *
 * <p>Para cada {@code key_ref} da união: o instante é o mais antigo entre as fontes, e o motivo vem
 * da WORM, do principal ou do {@code tombstone_log}, nessa ordem, conforme a fonte que o tem. A
 * união apaga do keystore, numa transação, toda chave com lápide em qualquer fonte (o mesmo passo 3
 * da destruição, que grava o {@code tombstone_log} que falta) e depois completa as outras duas
 * fontes repetindo os passos 1 e 2 da destruição, com o gancho. A chave restaurada sai primeiro,
 * para não depender da WORM nem do principal no ar.
 */
public final class TombstoneUnion {

  /**
   * Resultado da união. {@code withoutSigner}: {@code key_ref} sem signatário no principal. {@code
   * environmentUnknown}: lápide que não pôde ir à WORM porque nenhuma fonte diz o ambiente. {@code
   * wormPending} e {@code mainPending}: a gravação falhou; repetir a união completa. {@code
   * unavailableSources}: fontes que não puderam ser lidas ({@code worm} ou {@code main}); a união
   * segue com as outras.
   */
  public record UnionReport(
      Map<UUID, Tombstone> union,
      Set<UUID> deletedFromKeystore,
      Set<UUID> logCompleted,
      Set<UUID> wormCompleted,
      Set<UUID> mainCompleted,
      Set<UUID> withoutSigner,
      Set<UUID> environmentUnknown,
      Set<UUID> wormPending,
      Set<UUID> mainPending,
      Set<String> unavailableSources) {

    /** Se as três fontes ficaram completas. */
    public boolean complete() {
      return wormPending.isEmpty()
          && mainPending.isEmpty()
          && environmentUnknown.isEmpty()
          && unavailableSources.isEmpty();
    }
  }

  private final KeyDestruction destruction;

  public TombstoneUnion(KeyDestruction destruction) {
    this.destruction = destruction;
  }

  /**
   * Lê as três fontes e aplica a união. Recusa transação do principal ativa na thread. A WORM ou o
   * principal fora do ar não impedem a chave de sair do keystore; o keystore fora do ar sai com
   * {@link KeystoreAccessException}.
   */
  public UnionReport apply(@Nullable DestructionActor actor) {
    destruction.refuseCallerTransaction();
    Set<String> unavailable = new LinkedHashSet<>();
    Map<UUID, WormTombstones.Stored> worm = Map.of();
    try {
      worm = destruction.worm().all();
    } catch (RuntimeException e) {
      unavailable.add("worm");
    }
    Map<UUID, Tombstone> main = Map.of();
    try {
      main = destruction.mainTombstones().all();
    } catch (RuntimeException e) {
      unavailable.add("main");
    }
    Map<UUID, Tombstone> log = destruction.keystore().tombstoneLog();
    Map<UUID, Tombstone> union = merge(worm, main, log);
    Map<UUID, KeyEnvironment> present = destruction.keystore().presentKeys(union.keySet());

    Set<UUID> deleted = destruction.keystore().destroyAll(union.values());
    deleted.forEach(destruction.keys()::retire);
    Set<UUID> logCompleted = new LinkedHashSet<>(union.keySet());
    logCompleted.removeAll(log.keySet());

    Set<UUID> wormCompleted = new LinkedHashSet<>();
    Set<UUID> environmentUnknown = new LinkedHashSet<>();
    Set<UUID> wormPending = new LinkedHashSet<>();
    Set<UUID> mainCompleted = new LinkedHashSet<>();
    Set<UUID> mainPending = new LinkedHashSet<>();
    Set<UUID> withoutSigner = new LinkedHashSet<>();
    for (Tombstone tombstone : union.values()) {
      UUID keyRef = tombstone.keyRef();
      Optional<DestructionScope> scope = resolve(keyRef);
      if (scope.isEmpty()) {
        withoutSigner.add(keyRef);
      }
      if (!worm.containsKey(keyRef)) {
        KeyEnvironment environment =
            Optional.ofNullable(present.get(keyRef))
                .or(() -> scope.map(DestructionScope::environment))
                .orElse(null);
        if (environment == null) {
          environmentUnknown.add(keyRef);
        } else {
          try {
            if (destruction.writeWorm(environment, tombstone).isEmpty()) {
              wormCompleted.add(keyRef);
            }
          } catch (KeyDestructionPendingException e) {
            wormPending.add(keyRef);
          }
        }
      }
      if (!main.containsKey(keyRef)) {
        try {
          if (destruction.writeMain(tombstone, actor).inserted()) {
            mainCompleted.add(keyRef);
          }
        } catch (RuntimeException e) {
          mainPending.add(keyRef);
        }
      }
    }
    return new UnionReport(
        Collections.unmodifiableMap(union),
        deleted,
        logCompleted,
        wormCompleted,
        mainCompleted,
        withoutSigner,
        environmentUnknown,
        wormPending,
        mainPending,
        unavailable);
  }

  private Optional<DestructionScope> resolve(UUID keyRef) {
    try {
      return destruction.resolver().resolve(keyRef);
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  /** Une as três fontes: instante mais antigo; motivo da WORM, do principal ou do log. */
  static Map<UUID, Tombstone> merge(
      Map<UUID, WormTombstones.Stored> worm, Map<UUID, Tombstone> main, Map<UUID, Tombstone> log) {
    Map<UUID, Tombstone> union = new TreeMap<>();
    Map<UUID, Tombstone> wormTombstones = new LinkedHashMap<>();
    worm.forEach(
        (keyRef, stored) -> stored.tombstone().ifPresent(t -> wormTombstones.put(keyRef, t)));
    for (Map<UUID, Tombstone> source : java.util.List.of(wormTombstones, main, log)) {
      source.forEach((keyRef, tombstone) ->
          union.merge(
              keyRef,
              tombstone,
              (first, next) ->
                  new Tombstone(
                      keyRef,
                      next.destroyedAt().isBefore(first.destroyedAt())
                          ? next.destroyedAt()
                          : first.destroyedAt(),
                      first.reason())));
    }
    return union;
  }

  @Override
  public String toString() {
    return "TombstoneUnion";
  }
}
