package io.github.okeimind.audit;

import static io.github.okeimind.audit.AuditFixtures.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditFixtures.StoredEvent;
import io.github.okeimind.audit.AuditFixtures.Tenant;
import io.github.okeimind.audit.internal.DestroyedKeyEventCheck;
import io.github.okeimind.audit.internal.KeyDestroyedEventHook;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.DestructionActor;
import io.github.okeimind.privacy.DestructionFixture;
import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.DestructionScope;
import io.github.okeimind.privacy.DestructionScopeResolver;
import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.privacy.KeyDestruction;
import io.github.okeimind.privacy.KeyDestructionHook;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.TombstoneUnion;
import io.github.okeimind.shared.Jcs;
import io.github.okeimind.shared.MutableClock;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Evento {@code signer.key_destroyed} gravado pelo gancho da destruição de chave, na transação da
 * lápide do principal, que a destruição abre no contexto da conta do envelope. O principal roda no
 * papel {@code app_worker}, com a aplicação real da trilha; o keystore é a segunda instância, com o
 * papel {@code ks_app}, e a WORM é a local.
 */
@Testcontainers
class KeyDestroyedEventIT {

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @TempDir private static Path directory;

  private static DestructionFixture fixture;
  private static AuditApp app;
  private static DataSource worker;
  private static KeyService keys;
  private static MutableClock keyClock;
  private static Tenant tenant;
  private static final Map<UUID, DestructionScope> SCOPES = new ConcurrentHashMap<>();
  private static final DestructionScopeResolver RESOLVER =
      keyRef -> Optional.ofNullable(SCOPES.get(keyRef));

  @BeforeAll
  static void start() throws SQLException {
    fixture = DestructionFixture.start(MAIN, KEYSTORE, directory);
    MigratedPostgres database = fixture.main();
    tenant = AuditFixtures.account(database, AuditFixtures.organization(database), PRODUCTION);
    app = AuditApp.start(MAIN, database, "app_worker", 2);
    worker = app.context().getBean(DataSource.class);
    keyClock = new MutableClock(Instant.parse("2026-12-12T09:00:00Z"), ZoneOffset.UTC);
    keys = fixture.keyService(keyClock);
  }

  @AfterAll
  static void stop() {
    if (app != null) {
      app.close();
    }
  }

  /** Signatário novo num envelope novo com cadeia: a chave, o escopo e o resolvedor. */
  private static Signer signer() throws SQLException {
    AuditScope envelope = AuditScope.envelope(AuditFixtures.envelope(fixture.main(), tenant));
    app.startChain(tenant.account(), envelope);
    UUID keyRef = keys.create(tenant.accountId(), KeyEnvironment.PRODUCTION);
    UUID signerId = UUID.randomUUID();
    SCOPES.put(
        keyRef,
        new DestructionScope(
            signerId,
            KeyEnvironment.PRODUCTION,
            "envelope",
            envelope.id(),
            tenant.organizationId(),
            tenant.accountId()));
    return new Signer(keyRef, signerId, envelope);
  }

  record Signer(UUID keyRef, UUID signerId, AuditScope envelope) {}

  private static KeyDestruction destruction(KeyDestructionHook hook, @Nullable String failAfter) {
    return fixture.destruction(keys, worker, app.tenants(), RESOLVER, hook, failAfter);
  }

  private static KeyDestruction destruction() {
    return destruction(new KeyDestroyedEventHook(app.trail()), null);
  }

  private static List<StoredEvent> destroyedEvents(AuditScope envelope) throws SQLException {
    try (Connection admin = fixture.main().admin()) {
      return AuditFixtures.events(admin, PRODUCTION, envelope).stream()
          .filter(event -> event.type().equals("signer.key_destroyed"))
          .toList();
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> payload(StoredEvent event) {
    return (Map<String, Object>) Jcs.parse(event.payload());
  }

  // Evento na transação da lápide

  /**
   * O evento leva {@code signer_id}, {@code key_ref}, motivo e {@code destroyed_at}, este igual à
   * lápide (truncado em milissegundos), com o relógio em segundo inteiro, em {@code .500} e em
   * microssegundos.
   */
  @ParameterizedTest(name = "destroyed_at {0}")
  @ValueSource(
      strings = {"2026-12-12T15:00:00Z", "2026-12-12T15:00:00.500Z", "2026-12-12T15:00:00.123456Z"})
  void destructionRecordsTheEventWithTheTombstoneAndNoPersonalData(String at) throws Exception {
    Signer signer = signer();
    Instant destroyedAt = Instant.parse(at);

    ActorContext.run(
        AuditActor.platform("retention-purge"),
        () ->
            destruction()
                .destroy(
                    signer.keyRef(),
                    KeyEnvironment.PRODUCTION,
                    DestructionReason.RETENTION,
                    destroyedAt,
                    DestructionActor.platform()));

    List<StoredEvent> events = destroyedEvents(signer.envelope());
    assertThat(events).hasSize(1);
    StoredEvent event = events.getFirst();
    String millis = AuditCatalog.instant(destroyedAt.truncatedTo(ChronoUnit.MILLIS));
    assertThat(payload(event))
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(
                "signer_id",
                signer.signerId().toString(),
                "key_ref",
                signer.keyRef().toString(),
                "reason",
                "retention",
                "destroyed_at",
                millis));
    assertThat(event.actorType()).isEqualTo(ActorType.PLATFORM);
    assertThat(event.actorId()).isEqualTo("retention-purge");
    assertThat(event.onBehalfOf()).isNull();
    assertThat(event.recomputedHash()).isEqualTo(event.hash());
    assertThat(fixture.mainTombstone(signer.keyRef()))
        .contains(millis.replace("Z", "000Z") + " retention");
    assertThat(fixture.keyPresent(signer.keyRef())).isFalse();
  }

  @Test
  void repeatingTheDestructionDoesNotDuplicateTheEvent() throws Exception {
    Signer signer = signer();
    Instant at = Instant.parse("2026-12-12T15:00:00Z");
    AuditActor platform = AuditActor.platform("retention-purge");
    for (DestructionReason reason :
        List.of(DestructionReason.RETENTION, DestructionReason.CONTROLLER)) {
      ActorContext.run(
          platform,
          () ->
              destruction().destroy(signer.keyRef(), KeyEnvironment.PRODUCTION, reason, at, null));
    }

    assertThat(destroyedEvents(signer.envelope())).hasSize(1);
    assertThat(payload(destroyedEvents(signer.envelope()).getFirst()))
        .containsEntry("reason", "retention");
  }

  /**
   * Queda logo depois do {@code COMMIT} do principal: a lápide e o evento ficam juntos, e a chave
   * continua no keystore até a repetição, que não grava outro evento.
   */
  @Test
  void crashAfterStepTwoKeepsTheTombstoneAndTheEventTogether() throws Exception {
    Signer signer = signer();
    Instant at = Instant.parse("2026-12-12T15:00:00.500Z");
    AuditActor platform = AuditActor.platform("retention-purge");

    assertThatThrownBy(() ->
            ActorContext.run(
                platform,
                () ->
                    destruction(new KeyDestroyedEventHook(app.trail()), "MAIN_COMMITTED")
                        .destroy(
                            signer.keyRef(),
                            KeyEnvironment.PRODUCTION,
                            DestructionReason.RETENTION,
                            at,
                            null)))
        .hasMessage("crash after MAIN_COMMITTED");
    assertThat(fixture.mainTombstone(signer.keyRef())).isPresent();
    assertThat(destroyedEvents(signer.envelope())).hasSize(1);
    assertThat(fixture.keyPresent(signer.keyRef())).isTrue();

    ActorContext.run(
        platform,
        () ->
            destruction()
                .destroy(
                    signer.keyRef(),
                    KeyEnvironment.PRODUCTION,
                    DestructionReason.RETENTION,
                    at,
                    null));
    assertThat(fixture.keyPresent(signer.keyRef())).isFalse();
    assertThat(destroyedEvents(signer.envelope())).hasSize(1);
  }

  /**
   * Queda dentro da transação do passo 2, depois do evento: a lápide e o evento são desfeitos
   * juntos, e a chave continua no keystore.
   */
  @Test
  void crashInsideTheTransactionUndoesTheTombstoneAndTheEvent() throws Exception {
    Signer signer = signer();
    KeyDestroyedEventHook real = new KeyDestroyedEventHook(app.trail());
    KeyDestructionHook crashing =
        (tombstone, scope, actor) -> {
          real.tombstoneInserted(tombstone, scope, actor);
          throw new IllegalStateException("crash inside the main transaction");
        };

    assertThatThrownBy(() ->
            ActorContext.run(
                AuditActor.platform("retention-purge"),
                () ->
                    destruction(crashing, null)
                        .destroy(
                            signer.keyRef(),
                            KeyEnvironment.PRODUCTION,
                            DestructionReason.RETENTION,
                            Instant.parse("2026-12-12T15:00:00Z"),
                            null)))
        .hasMessage("crash inside the main transaction");
    assertThat(fixture.mainTombstone(signer.keyRef())).isEmpty();
    assertThat(destroyedEvents(signer.envelope())).isEmpty();
    assertThat(fixture.keyPresent(signer.keyRef())).isTrue();
  }

  /**
   * Sem ator declarado, o {@code append} recusa, a lápide do principal é desfeita e a destruição
   * para antes do keystore. A lápide da WORM, gravada no passo 1, fica: a repetição com ator, ou a
   * união do runbook, completa as outras fontes.
   */
  @Test
  void destructionWithoutAnActorStopsBeforeTheKeystoreAndLeavesOnlyTheWormTombstone()
      throws Exception {
    Signer signer = signer();

    assertThatThrownBy(() ->
            destruction()
                .destroy(
                    signer.keyRef(),
                    KeyEnvironment.PRODUCTION,
                    DestructionReason.DATA_SUBJECT,
                    Instant.parse("2026-12-12T15:00:00Z"),
                    null))
        .isInstanceOfSatisfying(
            AuditRejectedException.class,
            e -> assertThat(e.reason()).isEqualTo(AuditRejectedException.Reason.NO_ACTOR));
    assertThat(fixture.wormObject(KeyEnvironment.PRODUCTION, signer.keyRef()))
        .as("a lápide do passo 1 fica na WORM")
        .isPresent();
    assertThat(fixture.mainTombstone(signer.keyRef())).isEmpty();
    assertThat(destroyedEvents(signer.envelope())).isEmpty();
    assertThat(fixture.keyPresent(signer.keyRef())).isTrue();
  }

  // Ator

  /**
   * O ator vem do contexto: quem aceitou o pedido do titular, com {@code on_behalf_of} quando age
   * numa conta que não é a dele (credencial de organização, usuário do painel), e sem ele quando a
   * credencial é da própria conta; quem decidiu o expurgo do controlador.
   */
  @Test
  void actorOfTheEventComesFromTheContextWithOnBehalfOfWhenItActsForTheAccount() throws Exception {
    UUID credential = UUID.randomUUID();
    UUID panelUser = UUID.randomUUID();
    Map<AuditActor, UUID> expectedOnBehalfOf =
        Map.of(
            AuditActor.credential(credential, null), tenant.accountId(),
            AuditActor.panelUser(panelUser), tenant.accountId());
    for (Map.Entry<AuditActor, UUID> entry : expectedOnBehalfOf.entrySet()) {
      Signer signer = signer();
      ActorContext.run(
          entry.getKey(),
          () ->
              destruction()
                  .destroy(
                      signer.keyRef(),
                      KeyEnvironment.PRODUCTION,
                      DestructionReason.DATA_SUBJECT,
                      Instant.parse("2026-12-12T15:00:00Z"),
                      null));
      StoredEvent event = destroyedEvents(signer.envelope()).getFirst();
      assertThat(event.actorType()).isEqualTo(entry.getKey().type());
      assertThat(event.actorId()).isEqualTo(entry.getKey().id());
      assertThat(event.onBehalfOf()).isEqualTo(entry.getValue());
      assertThat(payload(event)).containsEntry("reason", "data_subject");
    }

    Signer own = signer();
    UUID ownCredential = UUID.randomUUID();
    ActorContext.run(
        AuditActor.credential(ownCredential, tenant.accountId()),
        () ->
            destruction()
                .destroy(
                    own.keyRef(),
                    KeyEnvironment.PRODUCTION,
                    DestructionReason.CONTROLLER,
                    Instant.parse("2026-12-12T15:00:00Z"),
                    null));
    StoredEvent ownEvent = destroyedEvents(own.envelope()).getFirst();
    assertThat(ownEvent.actorType()).isEqualTo(ActorType.CREDENTIAL);
    assertThat(ownEvent.actorId()).isEqualTo(ownCredential.toString());
    assertThat(ownEvent.onBehalfOf()).isNull();
    assertThat(payload(ownEvent)).containsEntry("reason", "controller");
  }

  // Queda depois da WORM e união do runbook

  /**
   * Queda logo depois da WORM, seguida da união do runbook rodada por um operador: o principal fica
   * com a lápide e o evento, com o operador como ator, e o verificador de destruição passa para a
   * chave.
   */
  @Test
  void crashAfterTheWormThenTheRunbookUnionLeavesTheTombstoneTheEventAndAPassingVerifier()
      throws Exception {
    Signer signer = signer();
    Instant at = Instant.parse("2026-12-12T15:00:00.500Z");
    assertThatThrownBy(() ->
            ActorContext.run(
                AuditActor.platform("retention-purge"),
                () ->
                    destruction(new KeyDestroyedEventHook(app.trail()), "WORM_WRITTEN")
                        .destroy(
                            signer.keyRef(),
                            KeyEnvironment.PRODUCTION,
                            DestructionReason.RETENTION,
                            at,
                            null)))
        .hasMessage("crash after WORM_WRITTEN");
    assertThat(fixture.mainTombstone(signer.keyRef())).isEmpty();
    assertThat(destroyedEvents(signer.envelope())).isEmpty();

    UUID operator = UUID.randomUUID();
    TombstoneUnion.UnionReport report =
        ActorContext.call(
            AuditActor.operator(operator),
            () ->
                new TombstoneUnion(destruction())
                    .apply(new DestructionActor("operator", operator, null)));

    assertThat(report.mainCompleted()).contains(signer.keyRef());
    assertThat(report.withoutSigner()).doesNotContain(signer.keyRef());
    assertThat(fixture.mainTombstone(signer.keyRef())).isPresent();
    List<StoredEvent> events = destroyedEvents(signer.envelope());
    assertThat(events).hasSize(1);
    assertThat(events.getFirst().actorType()).isEqualTo(ActorType.OPERATOR);
    assertThat(events.getFirst().actorId()).isEqualTo(operator.toString());
    assertThat(fixture.keyPresent(signer.keyRef())).isFalse();

    DestructionVerifier.Report verified =
        fixture.verifier(worker, List.of(new DestroyedKeyEventCheck(worker))).verify();
    for (DestructionVerifier.Alert alert : DestructionVerifier.Alert.values()) {
      assertThat(verified.of(alert)).as(alert.value()).doesNotContain(signer.keyRef());
    }
  }

  /**
   * Signatário que não existe no principal restaurado: a união grava só a lápide, sem evento, e o
   * relatório lista o {@code key_ref}.
   */
  @Test
  void unionWithoutTheSignerRecordsOnlyTheTombstoneAndListsTheKeyRef() throws Exception {
    Signer signer = signer();
    DestructionScope known = SCOPES.remove(signer.keyRef());
    assertThat(known).isNotNull();
    assertThatThrownBy(() ->
            ActorContext.run(
                AuditActor.platform("retention-purge"),
                () ->
                    destruction(new KeyDestroyedEventHook(app.trail()), "WORM_WRITTEN")
                        .destroy(
                            signer.keyRef(),
                            KeyEnvironment.PRODUCTION,
                            DestructionReason.RETENTION,
                            Instant.parse("2026-12-12T15:00:00Z"),
                            null)))
        .hasMessage("crash after WORM_WRITTEN");

    UUID operator = UUID.randomUUID();
    TombstoneUnion.UnionReport report =
        ActorContext.call(
            AuditActor.operator(operator),
            () ->
                new TombstoneUnion(destruction())
                    .apply(new DestructionActor("operator", operator, null)));

    assertThat(report.withoutSigner()).contains(signer.keyRef());
    assertThat(fixture.mainTombstone(signer.keyRef())).isPresent();
    assertThat(destroyedEvents(signer.envelope())).isEmpty();
  }
}
