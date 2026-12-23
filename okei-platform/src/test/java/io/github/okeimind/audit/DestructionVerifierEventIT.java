package io.github.okeimind.audit;

import static io.github.okeimind.audit.AuditFixtures.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.AuditFixtures.Tenant;
import io.github.okeimind.audit.internal.DestroyedKeyEventCheck;
import io.github.okeimind.audit.internal.DestroyedKeyEventCheck.EventCount;
import io.github.okeimind.audit.internal.DestroyedKeyEventCheck.EventCounts;
import io.github.okeimind.audit.internal.KeyDestroyedEventHook;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.DestructionFixture;
import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.DestructionScope;
import io.github.okeimind.privacy.DestructionScopeResolver;
import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.privacy.DestructionVerifier.Alert;
import io.github.okeimind.privacy.KeyDestructionHook;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.shared.MutableClock;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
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
 * Item 3 do verificador de destruição: toda lápide do principal tem exatamente um evento {@code
 * signer.key_destroyed} com o mesmo {@code key_ref}, e todo evento desse tipo tem a lápide. Os
 * eventos de todos os tenants vêm da {@code list_destroyed_key_events}, pelo papel {@code
 * app_worker}, sem {@code BYPASSRLS}. Cada reprovação tem um controle que passa, e o verificador
 * sem o item 3 deixa as três reprovações verdes.
 */
@Testcontainers
class DestructionVerifierEventIT {

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @TempDir private static Path directory;

  private static DestructionFixture fixture;
  private static AuditApp app;
  private static DataSource worker;
  private static KeyService keys;
  private static Tenant tenant;
  private static Tenant other;
  private static final Map<UUID, DestructionScope> SCOPES = new ConcurrentHashMap<>();
  private static final DestructionScopeResolver RESOLVER =
      keyRef -> Optional.ofNullable(SCOPES.get(keyRef));

  @BeforeAll
  static void start() throws SQLException {
    fixture = DestructionFixture.start(MAIN, KEYSTORE, directory);
    MigratedPostgres database = fixture.main();
    tenant = AuditFixtures.account(database, AuditFixtures.organization(database), PRODUCTION);
    other =
        AuditFixtures.account(
            database, AuditFixtures.organization(database), AuditFixtures.SANDBOX);
    app = AuditApp.start(MAIN, database, "app_worker", 2);
    worker = app.context().getBean(DataSource.class);
    keys =
        fixture.keyService(new MutableClock(Instant.parse("2026-12-12T09:00:00Z"), ZoneOffset.UTC));
  }

  @AfterAll
  static void stop() {
    if (app != null) {
      app.close();
    }
  }

  private static KeyEnvironment environmentOf(Tenant owner) {
    return KeyEnvironment.fromValue(owner.environment());
  }

  /** Chave de um signatário num envelope novo, com cadeia, na conta dada. */
  private static UUID signerKey(Tenant owner) throws SQLException {
    AuditScope envelope = AuditScope.envelope(AuditFixtures.envelope(fixture.main(), owner));
    app.startChain(owner.account(), envelope);
    UUID keyRef = keys.create(owner.accountId(), environmentOf(owner));
    SCOPES.put(
        keyRef,
        new DestructionScope(
            UUID.randomUUID(),
            environmentOf(owner),
            "envelope",
            envelope.id(),
            owner.organizationId(),
            owner.accountId()));
    return keyRef;
  }

  private static void destroy(UUID keyRef, Tenant owner, KeyDestructionHook hook) {
    ActorContext.run(
        AuditActor.platform("retention-purge"),
        () ->
            fixture
                .destruction(keys, worker, app.tenants(), RESOLVER, hook, null)
                .destroy(
                    keyRef,
                    environmentOf(owner),
                    DestructionReason.RETENTION,
                    Instant.parse("2026-12-12T15:00:00Z"),
                    null));
  }

  private static void destroyWithEvent(UUID keyRef, Tenant owner) {
    destroy(keyRef, owner, new KeyDestroyedEventHook(app.trail()));
  }

  /** Grava, pelo {@code append} real, mais um evento {@code signer.key_destroyed} da chave. */
  private static void extraEvent(UUID keyRef, Tenant owner) {
    DestructionScope scope = SCOPES.get(keyRef);
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("signer_id", scope.signerId().toString());
    data.put("key_ref", keyRef.toString());
    data.put("reason", "retention");
    data.put("destroyed_at", "2026-12-12T15:00:00.000Z");
    app.append(
        owner.account(),
        AuditActor.operator(UUID.randomUUID()),
        AuditScope.envelope(scope.trailScopeId()),
        AuditEventTypes.SIGNER_KEY_DESTROYED,
        data);
  }

  private static DestructionVerifier.Report verify(List<DestructionVerifier.Check> checks) {
    return fixture.verifier(worker, checks).verify();
  }

  private static DestructionVerifier.Report withItemThree() {
    return verify(List.of(new DestroyedKeyEventCheck(worker)));
  }

  private static DestructionVerifier.Report withoutItemThree() {
    return verify(List.of());
  }

  // Reprovações e controles

  @Test
  void tombstoneWithOneEventPassesInBothTenantsAndEnvironments() throws Exception {
    UUID production = signerKey(tenant);
    UUID sandbox = signerKey(other);
    destroyWithEvent(production, tenant);
    destroyWithEvent(sandbox, other);

    DestructionVerifier.Report report = withItemThree();
    for (Alert alert : Alert.values()) {
      assertThat(report.of(alert)).as(alert.value()).doesNotContain(production, sandbox);
    }
  }

  @Test
  void tombstoneWithoutEventFailsOnlyWithItemThree() throws Exception {
    UUID control = signerKey(tenant);
    destroyWithEvent(control, tenant);
    UUID missing = signerKey(tenant);
    destroy(missing, tenant, KeyDestructionHook.NONE);

    assertThat(withItemThree().of(Alert.KEY_DESTRUCTION_INCOMPLETE))
        .contains(missing)
        .doesNotContain(control);
    assertThat(withoutItemThree().of(Alert.KEY_DESTRUCTION_INCOMPLETE)).doesNotContain(missing);
  }

  @Test
  void eventWithoutTombstoneFailsOnlyWithItemThree() throws Exception {
    UUID control = signerKey(tenant);
    destroyWithEvent(control, tenant);
    UUID orphan = signerKey(other);
    extraEvent(orphan, other);

    assertThat(fixture.mainTombstone(orphan)).isEmpty();
    assertThat(withItemThree().of(Alert.KEY_DESTRUCTION_INCOMPLETE))
        .contains(orphan)
        .doesNotContain(control);
    assertThat(withoutItemThree().of(Alert.KEY_DESTRUCTION_INCOMPLETE)).doesNotContain(orphan);
  }

  @Test
  void twoEventsForOneTombstoneFailOnlyWithItemThree() throws Exception {
    UUID control = signerKey(tenant);
    destroyWithEvent(control, tenant);
    UUID doubled = signerKey(tenant);
    destroyWithEvent(doubled, tenant);
    extraEvent(doubled, tenant);

    assertThat(withItemThree().of(Alert.KEY_DESTRUCTION_INCOMPLETE))
        .contains(doubled)
        .doesNotContain(control);
    assertThat(withoutItemThree().of(Alert.KEY_DESTRUCTION_INCOMPLETE)).doesNotContain(doubled);
  }

  // Correção

  /**
   * Repetir a destruição não corrige o item 3: a lápide sem evento continua sem evento, e o evento
   * sem lápide ganha um segundo evento. Os achados do item 3 vão para investigação; o do item 2 (a
   * queda depois do principal, que a repetição corrige) não vai.
   */
  @Test
  void repeatingTheDestructionDoesNotCorrectItemThreeWhichGoesToInvestigation() throws Exception {
    UUID missing = signerKey(tenant);
    destroy(missing, tenant, KeyDestructionHook.NONE);
    UUID orphan = signerKey(tenant);
    extraEvent(orphan, tenant);
    UUID crashed = signerKey(tenant);
    try {
      ActorContext.run(
          AuditActor.platform("retention-purge"),
          () ->
              fixture
                  .destruction(
                      keys,
                      worker,
                      app.tenants(),
                      RESOLVER,
                      new KeyDestroyedEventHook(app.trail()),
                      "MAIN_COMMITTED")
                  .destroy(
                      crashed,
                      KeyEnvironment.PRODUCTION,
                      DestructionReason.RETENTION,
                      Instant.parse("2026-12-12T15:00:00Z"),
                      null));
    } catch (IllegalStateException expected) {
      // queda injetada depois do principal
    }

    DestructionVerifier.Report before = withItemThree();
    assertThat(before.of(Alert.KEY_DESTRUCTION_INCOMPLETE)).contains(missing, orphan, crashed);
    assertThat(before.toInvestigate(Alert.KEY_DESTRUCTION_INCOMPLETE))
        .contains(missing, orphan)
        .doesNotContain(crashed);

    destroy(missing, tenant, new KeyDestroyedEventHook(app.trail()));
    destroyWithEvent(orphan, tenant);
    destroyWithEvent(crashed, tenant);

    DestructionVerifier.Report after = withItemThree();
    assertThat(after.of(Alert.KEY_DESTRUCTION_INCOMPLETE))
        .contains(missing, orphan)
        .doesNotContain(crashed);
    assertThat(after.toInvestigate(Alert.KEY_DESTRUCTION_INCOMPLETE)).contains(missing, orphan);
    assertThat(countOf(orphan)).isEqualTo(2);
    assertThat(countOf(missing)).isZero();
    assertThat(Alert.KEY_DESTRUCTION_INCOMPLETE.correctable()).isTrue();
    assertThat(new DestroyedKeyEventCheck(worker).correctable()).isFalse();
  }

  private static long countOf(UUID keyRef) {
    return DestroyedKeyEventCheck.database(worker)
        .page(null, DestroyedKeyEventCheck.MAX_PAGE)
        .stream()
        .filter(row -> row.keyRef().equals(keyRef))
        .mapToLong(EventCount::count)
        .findFirst()
        .orElse(0);
  }

  // Paginação

  /**
   * Com página menor que o número de {@code key_ref}, a paginação por {@code p_after} percorre a
   * lista inteira, na ordem do banco, sem repetir nem pular, e dá os mesmos achados da página
   * cheia. As chaves aleatórias têm o primeiro bit ligado e desligado, onde a ordem com sinal do
   * Java difere da ordem do banco.
   */
  @ParameterizedTest(name = "página de {0}")
  @ValueSource(ints = {1, 2, 3, 7})
  void pagingWalksEveryKeyRefOnceInTheDatabaseOrder(int pageSize) throws Exception {
    List<UUID> controls = new ArrayList<>();
    Set<Boolean> controlSigns = new HashSet<>();
    for (int i = 0; controls.size() < 6 || controlSigns.size() < 2; i++) {
      Tenant owner = i % 2 == 0 ? tenant : other;
      UUID keyRef = signerKey(owner);
      destroyWithEvent(keyRef, owner);
      controls.add(keyRef);
      controlSigns.add(keyRef.getMostSignificantBits() < 0);
    }
    UUID missing = signerKey(tenant);
    destroy(missing, tenant, KeyDestructionHook.NONE);
    UUID orphan = signerKey(other);
    extraEvent(orphan, other);

    EventCounts database = DestroyedKeyEventCheck.database(worker);
    List<UUID> walked = new ArrayList<>();
    List<Integer> pageSizes = new ArrayList<>();
    EventCounts recording =
        (after, limit) -> {
          List<EventCount> page = database.page(after, limit);
          page.forEach(row -> walked.add(row.keyRef()));
          pageSizes.add(page.size());
          return page;
        };
    DestructionVerifier.Report paged =
        verify(List.of(new DestroyedKeyEventCheck(recording, pageSize)));
    DestructionVerifier.Report full = withItemThree();

    List<UUID> everything =
        database.page(null, DestroyedKeyEventCheck.MAX_PAGE).stream()
            .map(EventCount::keyRef)
            .toList();
    assertThat(everything.size()).isGreaterThan(pageSize);
    assertThat(walked).containsExactlyElementsOf(everything);
    assertThat(new HashSet<>(walked)).hasSameSizeAs(walked);
    assertThat(pageSizes.getLast()).isLessThan(pageSize);
    List<UUID> sorted = new ArrayList<>(walked);
    sorted.sort(DestroyedKeyEventCheckOrder.DATABASE);
    assertThat(walked).containsExactlyElementsOf(sorted);
    assertThat(paged.of(Alert.KEY_DESTRUCTION_INCOMPLETE))
        .isEqualTo(full.of(Alert.KEY_DESTRUCTION_INCOMPLETE))
        .contains(missing, orphan)
        .doesNotContainAnyElementsOf(controls);
  }

  /** A ordem do banco, sem depender da classe que o teste vigia. */
  static final class DestroyedKeyEventCheckOrder {
    static final java.util.Comparator<UUID> DATABASE =
        java.util.Comparator.comparing(UUID::toString);

    private DestroyedKeyEventCheckOrder() {}
  }
}
