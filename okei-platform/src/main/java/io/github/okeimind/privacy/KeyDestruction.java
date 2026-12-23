package io.github.okeimind.privacy;

import io.github.okeimind.privacy.internal.keys.SignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.SignerKeyTombstoneRepository;
import io.github.okeimind.privacy.internal.keys.WormTombstones;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Destruição da chave do signatário em quatro passos, nesta ordem, cada um idempotente:
 *
 * <ol>
 *   <li>lápide na WORM, {@code tombstones/{ambiente}/{key_ref}}, só se a chave não existir;
 *   <li>no banco principal, numa transação própria, a linha de {@code signer_key_tombstone} com
 *       {@code ON CONFLICT DO NOTHING} e o {@link KeyDestructionHook}, só quando a lápide entrou
 *       agora e o signatário é conhecido; {@code COMMIT} antes do passo 3. Com o signatário
 *       conhecido e o {@link TenantContext}, a transação é aberta no contexto da conta do escopo da
 *       trilha, para o gancho gravar em tabela de tenant na mesma transação;
 *   <li>no keystore, numa transação, a lápide no {@code tombstone_log} e o {@code DELETE} da {@code
 *       signer_key}, juntos, pela função {@code destroy_signer_key};
 *   <li>depois do {@code COMMIT} do keystore, a chave sai do cache desta instância.
 * </ol>
 *
 * <p>Quando a WORM já tem a lápide, os passos 2 e 3 usam a dela, e repetir a destruição com outro
 * motivo ou instante não muda nada. Sem a WORM, a destruição não começa ({@link
 * KeyDestructionPendingException}). Chamada com transação do principal ativa na thread, ela recusa
 * antes de qualquer escrita ({@link DestructionInTransactionException}), porque o principal só
 * confirmaria no fim da transação de quem chama, depois do keystore.
 *
 * <p>Outra instância que tinha a chave em cache ainda a serve por até 60 s. Na instância que
 * destrói, a retirada é definitiva: um desembrulho que leu a linha antes do {@code COMMIT} não
 * grava a chave no cache depois da retirada.
 */
public final class KeyDestruction {

  /** Pontos depois de cada passo, para os testes de queda. */
  enum Step {
    WORM_WRITTEN,
    MAIN_COMMITTED,
    KEYSTORE_BEFORE_COMMIT,
    KEYSTORE_COMMITTED
  }

  /** Observa cada passo; o padrão não faz nada. */
  @FunctionalInterface
  interface Probe {
    Probe NONE = (step, keyRef) -> {};

    void after(Step step, UUID keyRef);
  }

  private final KeyService keys;
  private final SignerKeyRepository keystore;
  private final SignerKeyTombstoneRepository mainTombstones;
  private final WormTombstones worm;
  private final DataSource main;
  private final TransactionTemplate mainTransaction;
  private final DestructionScopeResolver resolver;
  private final KeyDestructionHook hook;
  private final Probe probe;
  private final @Nullable TenantContext tenants;

  public KeyDestruction(
      KeyService keys,
      SignerKeyRepository keystore,
      SignerKeyTombstoneRepository mainTombstones,
      WormPort worm,
      DataSource main,
      DestructionScopeResolver resolver,
      KeyDestructionHook hook) {
    this(keys, keystore, mainTombstones, worm, main, resolver, hook, Probe.NONE, null);
  }

  /**
   * Destruição com o {@link TenantContext} do banco principal: com o signatário conhecido, a
   * transação do passo 2 é aberta no contexto da conta do escopo da trilha. O {@code DataSource}
   * precisa ser o mesmo do {@code TenantContext}.
   */
  public KeyDestruction(
      KeyService keys,
      SignerKeyRepository keystore,
      SignerKeyTombstoneRepository mainTombstones,
      WormPort worm,
      DataSource main,
      TenantContext tenants,
      DestructionScopeResolver resolver,
      KeyDestructionHook hook) {
    this(keys, keystore, mainTombstones, worm, main, resolver, hook, Probe.NONE, tenants);
  }

  KeyDestruction(
      KeyService keys,
      SignerKeyRepository keystore,
      SignerKeyTombstoneRepository mainTombstones,
      WormPort worm,
      DataSource main,
      DestructionScopeResolver resolver,
      KeyDestructionHook hook,
      Probe probe) {
    this(keys, keystore, mainTombstones, worm, main, resolver, hook, probe, null);
  }

  KeyDestruction(
      KeyService keys,
      SignerKeyRepository keystore,
      SignerKeyTombstoneRepository mainTombstones,
      WormPort worm,
      DataSource main,
      DestructionScopeResolver resolver,
      KeyDestructionHook hook,
      Probe probe,
      @Nullable TenantContext tenants) {
    this.keys = keys;
    this.keystore = keystore;
    this.mainTombstones = mainTombstones;
    this.worm = new WormTombstones(worm);
    this.main = main;
    this.mainTransaction = new TransactionTemplate(new DataSourceTransactionManager(main));
    this.resolver = resolver;
    this.hook = hook;
    this.probe = probe;
    this.tenants = tenants;
  }

  /**
   * Destrói a chave. O instante é lido uma vez do {@code Clock} por quem chama e sai igual nas três
   * lápides, em milissegundos. Destruir um {@code key_ref} que não existe grava só as lápides.
   *
   * @param environment ambiente do tenant dono da chave, que monta a chave da WORM
   * @throws DestructionInTransactionException com transação do principal ativa na thread
   * @throws KeyDestructionPendingException se a WORM não aceitar a lápide
   */
  public DestructionReport destroy(
      UUID keyRef,
      KeyEnvironment environment,
      DestructionReason reason,
      Instant destroyedAt,
      @Nullable DestructionActor actor) {
    refuseCallerTransaction();
    Tombstone requested = new Tombstone(keyRef, destroyedAt, reason);

    Optional<Tombstone> existing = writeWorm(environment, requested);
    Tombstone tombstone = existing.orElse(requested);
    probe.after(Step.WORM_WRITTEN, keyRef);

    MainOutcome mainOutcome = writeMain(tombstone, actor);
    probe.after(Step.MAIN_COMMITTED, keyRef);

    boolean deleted =
        keystore.destroy(tombstone, () -> probe.after(Step.KEYSTORE_BEFORE_COMMIT, keyRef));
    keys.retire(keyRef);
    probe.after(Step.KEYSTORE_COMMITTED, keyRef);

    return new DestructionReport(
        tombstone, existing.isEmpty(), mainOutcome.inserted(), deleted, mainOutcome.signerKnown());
  }

  /** Recusa com transação do principal ativa na thread, antes de qualquer escrita. */
  void refuseCallerTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.hasResource(main)) {
      throw new DestructionInTransactionException();
    }
  }

  /** Passo 1. Vazio quando gravou agora; a lápide que já estava, quando a chave existia. */
  Optional<Tombstone> writeWorm(KeyEnvironment environment, Tombstone tombstone) {
    try {
      return worm.putIfAbsent(environment, tombstone);
    } catch (RuntimeException e) {
      throw new KeyDestructionPendingException();
    }
  }

  record MainOutcome(boolean inserted, boolean signerKnown) {}

  /**
   * Passo 2, numa transação própria do principal, com o gancho quando a lápide entrou agora. O
   * escopo é resolvido antes da transação: com o signatário conhecido e o {@link TenantContext}, a
   * transação é aberta no contexto da conta do escopo da trilha.
   */
  MainOutcome writeMain(Tombstone tombstone, @Nullable DestructionActor actor) {
    Optional<DestructionScope> scope = resolver.resolve(tombstone.keyRef());
    TransactionCallback<MainOutcome> work =
        status -> {
          boolean inserted = mainTombstones.insertIfAbsent(tombstone);
          if (inserted && scope.isPresent()) {
            hook.tombstoneInserted(tombstone, scope.get(), actor);
          }
          return new MainOutcome(inserted, scope.isPresent());
        };
    MainOutcome outcome =
        scope.isPresent() && tenants != null
            ? tenants.call(tenantOf(scope.get()), work)
            : mainTransaction.execute(work);
    if (outcome == null) {
      throw new IllegalStateException("main transaction returned no outcome");
    }
    return outcome;
  }

  private static TenantScope tenantOf(DestructionScope scope) {
    return TenantScope.account(
        scope.environment().value(), scope.organizationId(), scope.accountId());
  }

  KeyService keys() {
    return keys;
  }

  SignerKeyRepository keystore() {
    return keystore;
  }

  SignerKeyTombstoneRepository mainTombstones() {
    return mainTombstones;
  }

  WormTombstones worm() {
    return worm;
  }

  DestructionScopeResolver resolver() {
    return resolver;
  }

  @Override
  public String toString() {
    return "KeyDestruction";
  }
}
