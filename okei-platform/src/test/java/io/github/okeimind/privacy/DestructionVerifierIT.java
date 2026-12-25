package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.DestructionVerifier.Alert;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyTombstoneRepository;
import io.github.okeimind.privacy.internal.keys.KeyMaintenanceSchedules;
import io.github.okeimind.privacy.internal.keys.TombstoneWormKeys;
import io.github.okeimind.privacy.internal.keys.WormTombstones;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.SimulatedWorm;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Verificador de destruição: cada cobrança reprova numa fixture própria, e uma chave destruída
 * pelos quatro passos é o controle que passa em todas. As fixtures gravam as lápides direto em cada
 * fonte, pelo papel de runtime de cada banco. A repetição da destruição roda no adaptador do
 * provedor, sobre o servidor simulado, nos dois modos de escrita.
 */
@Testcontainers
class DestructionVerifierIT {

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @TempDir static Path directory;

  private static DestructionFixture fixture;

  private static final MutableClock CLOCK =
      new MutableClock(Instant.parse("2026-12-12T23:00:00Z"), ZoneOffset.UTC);

  @BeforeAll
  static void start() throws SQLException {
    fixture = DestructionFixture.start(MAIN, KEYSTORE, directory);
  }

  private static DestructionVerifier verifier(WormPort worm, SimpleMeterRegistry registry) {
    return new DestructionVerifier(
        new JdbcSignerKeyRepository(fixture.keystoreApp()),
        new JdbcSignerKeyTombstoneRepository(fixture.worker()),
        worm,
        registry,
        CLOCK,
        List.of());
  }

  /** Controle: chave destruída pelos quatro passos. */
  private static UUID destroyedByTheFourSteps() {
    KeyService keys = fixture.keyService(CLOCK);
    UUID keyRef = keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    CLOCK.advance(Duration.ofMillis(500));
    fixture
        .destruction(keys)
        .destroy(
            keyRef, KeyEnvironment.PRODUCTION, DestructionReason.RETENTION, CLOCK.instant(), null);
    return keyRef;
  }

  private static Tombstone tombstone(UUID keyRef) {
    CLOCK.advance(Duration.ofSeconds(1));
    return new Tombstone(keyRef, CLOCK.instant(), DestructionReason.DATA_SUBJECT);
  }

  private static void worm(Tombstone tombstone) {
    new WormTombstones(fixture.worm()).putIfAbsent(KeyEnvironment.PRODUCTION, tombstone);
  }

  private static void main(Tombstone tombstone) {
    new JdbcSignerKeyTombstoneRepository(fixture.worker()).insertIfAbsent(tombstone);
  }

  private static void log(Tombstone tombstone) throws SQLException {
    try (Connection app = fixture.keystoreApp().getConnection();
        PreparedStatement insert =
            app.prepareStatement("INSERT INTO tombstone_log VALUES (?, ?, ?)")) {
      insert.setObject(1, tombstone.keyRef());
      insert.setTimestamp(2, Timestamp.from(tombstone.destroyedAt()));
      insert.setString(3, tombstone.reason().value());
      insert.executeUpdate();
    }
  }

  private static void assertOnlyIn(DestructionVerifier.Report report, UUID keyRef, Alert alert) {
    for (Alert each : Alert.values()) {
      if (each == alert) {
        assertThat(report.of(each)).as(each.value()).contains(keyRef);
      } else {
        assertThat(report.of(each)).as(each.value()).doesNotContain(keyRef);
      }
    }
  }

  private static void assertPasses(DestructionVerifier.Report report, UUID control) {
    assertThat(report.findings().values()).noneMatch(keyRefs -> keyRefs.contains(control));
  }

  // Item 1

  @Test
  void destroyedKeyBackInTheKeystoreIsPresent() throws Exception {
    UUID control = destroyedByTheFourSteps();
    KeyService keys = fixture.keyService(CLOCK);
    UUID keyRef = keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    Tombstone tombstone = tombstone(keyRef);
    worm(tombstone);
    main(tombstone);
    log(tombstone);

    DestructionVerifier.Report report =
        verifier(fixture.worm(), new SimpleMeterRegistry()).verify();

    assertOnlyIn(report, keyRef, Alert.DESTROYED_KEY_PRESENT);
    assertPasses(report, control);
    assertThat(Alert.DESTROYED_KEY_PRESENT.correctable()).isTrue();
  }

  // Item 2

  @Test
  void tombstoneInOneSourceOnlyIsIncompleteForEachSource() throws Exception {
    UUID control = destroyedByTheFourSteps();
    UUID onlyWorm = UUID.randomUUID();
    UUID onlyMain = UUID.randomUUID();
    UUID onlyLog = UUID.randomUUID();
    worm(tombstone(onlyWorm));
    main(tombstone(onlyMain));
    log(tombstone(onlyLog));

    DestructionVerifier.Report report =
        verifier(fixture.worm(), new SimpleMeterRegistry()).verify();

    for (UUID keyRef : List.of(onlyWorm, onlyMain, onlyLog)) {
      assertOnlyIn(report, keyRef, Alert.KEY_DESTRUCTION_INCOMPLETE);
    }
    assertPasses(report, control);
  }

  @Test
  void differentReasonOrInstantInOneSourceIsIncomplete() throws Exception {
    UUID control = destroyedByTheFourSteps();
    UUID otherReason = UUID.randomUUID();
    Tombstone first = tombstone(otherReason);
    worm(first);
    main(new Tombstone(otherReason, first.destroyedAt(), DestructionReason.CONTROLLER));
    log(first);
    UUID otherInstant = UUID.randomUUID();
    Tombstone second = tombstone(otherInstant);
    worm(second);
    main(second);
    log(new Tombstone(otherInstant, second.destroyedAt().plusMillis(1), second.reason()));

    DestructionVerifier.Report report =
        verifier(fixture.worm(), new SimpleMeterRegistry()).verify();

    assertOnlyIn(report, otherReason, Alert.KEY_DESTRUCTION_INCOMPLETE);
    assertOnlyIn(report, otherInstant, Alert.KEY_DESTRUCTION_INCOMPLETE);
    assertPasses(report, control);
  }

  // Item 4

  /** WORM que guarda uma versão nova numa gravação sem condição, como um bucket versionado. */
  private static final class VersionedWorm implements WormPort {
    private final WormPort delegate;
    private final Map<String, List<byte[]>> extra = new ConcurrentHashMap<>();

    VersionedWorm(WormPort delegate) {
      this.delegate = delegate;
    }

    void overwrite(String key, byte[] content) {
      extra.computeIfAbsent(key, k -> new ArrayList<>()).add(content);
    }

    @Override
    public String putIfAbsent(String key, byte[] content) {
      return delegate.putIfAbsent(key, content);
    }

    @Override
    public Optional<byte[]> read(String key, String versionId) {
      return versionId.startsWith("extra-")
          ? Optional.of(extra.get(key).get(Integer.parseInt(versionId.substring(6))))
          : delegate.read(key, versionId);
    }

    @Override
    public List<String> list(String prefix) {
      return delegate.list(prefix);
    }

    @Override
    public List<String> versions(String key) {
      List<String> versions = new ArrayList<>(delegate.versions(key));
      for (int i = 0; i < extra.getOrDefault(key, List.of()).size(); i++) {
        versions.add("extra-" + i);
      }
      return versions;
    }

    @Override
    public Optional<io.github.okeimind.shared.WormRetention> retention(
        String key, String versionId) {
      return delegate.retention(key, versionId);
    }

    @Override
    public io.github.okeimind.shared.WormBucketLock bucketLock(
        io.github.okeimind.shared.WormEnvironment environment) {
      return delegate.bucketLock(environment);
    }
  }

  @Test
  void secondVersionOfATombstoneObjectIsAnExtraVersionForInvestigation() throws Exception {
    UUID control = destroyedByTheFourSteps();
    UUID keyRef = destroyedByTheFourSteps();
    VersionedWorm worm = new VersionedWorm(fixture.worm());
    worm.overwrite(
        TombstoneWormKeys.of(KeyEnvironment.PRODUCTION, keyRef),
        "{\"changed\":true}".getBytes(StandardCharsets.UTF_8));

    DestructionVerifier.Report report = verifier(worm, new SimpleMeterRegistry()).verify();

    assertOnlyIn(report, keyRef, Alert.ANCHOR_EXTRA_VERSION);
    assertPasses(report, control);
    assertThat(Alert.ANCHOR_EXTRA_VERSION.correctable()).isFalse();
  }

  // Repetição da destruição no adaptador do provedor

  private static UUID newKey() {
    return fixture.keyService(CLOCK).create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
  }

  private static DestructionReport destroy(WormPort worm, UUID keyRef, DestructionReason reason) {
    CLOCK.advance(Duration.ofSeconds(1));
    return fixture
        .destruction(
            fixture.keyService(CLOCK),
            worm,
            DestructionScopeResolver.NONE,
            KeyDestructionHook.NONE,
            KeyDestruction.Probe.NONE)
        .destroy(keyRef, KeyEnvironment.PRODUCTION, reason, CLOCK.instant(), null);
  }

  private static void assertOneWriteAndNoAlert(SimulatedWorm simulated, WormPort worm, UUID keyRef)
      throws Exception {
    DestructionVerifier.Report report = verifier(worm, new SimpleMeterRegistry()).verify();
    assertSoftly(softly -> {
      softly.assertThat(simulated.server.count("PutObject")).as("write requests").isEqualTo(1);
      softly
          .assertThat(
              simulated.server.stored(
                  simulated.production, TombstoneWormKeys.of(KeyEnvironment.PRODUCTION, keyRef)))
          .as("versions")
          .hasSize(1);
      for (Alert alert : Alert.values()) {
        softly.assertThat(report.of(alert)).as(alert.value()).doesNotContain(keyRef);
      }
    });
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void destroyingTheSameKeyTwiceWritesOneTombstoneVersion(boolean conditional) throws Exception {
    try (SimulatedWorm simulated = SimulatedWorm.start(CLOCK)) {
      WormPort worm = conditional ? simulated.conditional() : simulated.unconditional();
      UUID keyRef = newKey();

      DestructionReport first = destroy(worm, keyRef, DestructionReason.RETENTION);
      DestructionReport second = destroy(worm, keyRef, DestructionReason.DATA_SUBJECT);

      assertThat(second.tombstone()).isEqualTo(first.tombstone());
      assertOneWriteAndNoAlert(simulated, worm, keyRef);
    }
  }

  /** A recusa do provedor não vem: quem impede a segunda versão é a listagem antes de gravar. */
  @Test
  void aProviderThatIgnoresTheConditionStillKeepsOneVersionOfARepeatedDestruction()
      throws Exception {
    try (SimulatedWorm simulated = SimulatedWorm.start(CLOCK)) {
      simulated.server.ignoringTheWriteCondition();
      WormPort worm = simulated.conditional();
      UUID keyRef = newKey();

      DestructionReport first = destroy(worm, keyRef, DestructionReason.RETENTION);
      DestructionReport second = destroy(worm, keyRef, DestructionReason.DATA_SUBJECT);

      assertThat(second.tombstone()).isEqualTo(first.tombstone());
      assertOneWriteAndNoAlert(simulated, worm, keyRef);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void retryingADestructionWhoseWriteTimedOutAfterBeingAppliedWritesOneVersion(boolean conditional)
      throws Exception {
    try (SimulatedWorm simulated = SimulatedWorm.start(CLOCK)) {
      simulated.readTimeout = Duration.ofSeconds(1);
      WormPort worm = conditional ? simulated.conditional() : simulated.unconditional();
      UUID keyRef = newKey();
      simulated.server.delaying("PutObject", Duration.ofSeconds(20), true);

      assertThatThrownBy(() -> destroy(worm, keyRef, DestructionReason.RETENTION))
          .isInstanceOf(KeyDestructionPendingException.class);
      assertThat(fixture.keyPresent(keyRef)).isTrue();
      Instant applied = CLOCK.instant();
      simulated.server.healthy();

      DestructionReport retried = destroy(worm, keyRef, DestructionReason.CONTROLLER);

      assertThat(retried.tombstone())
          .isEqualTo(new Tombstone(keyRef, applied, DestructionReason.RETENTION));
      assertThat(fixture.keyPresent(keyRef)).isFalse();
      assertOneWriteAndNoAlert(simulated, worm, keyRef);
    }
  }

  /**
   * Sem saber se a lápide já existe, a destruição não grava: nem a primeira, nem outra por cima.
   */
  @ParameterizedTest
  @CsvSource({
    "false, 500, InternalError",
    "false, 503, SlowDown",
    "false, 403, AccessDenied",
    "true, 500, InternalError",
    "true, 503, SlowDown",
    "true, 403, AccessDenied"
  })
  void aFailedListingNeverWritesTheTombstone(boolean conditional, int status, String code)
      throws Exception {
    try (SimulatedWorm simulated = SimulatedWorm.start(CLOCK)) {
      WormPort worm = conditional ? simulated.conditional() : simulated.unconditional();
      UUID absent = newKey();
      UUID written = newKey();
      DestructionReport first = destroy(worm, written, DestructionReason.RETENTION);
      simulated.server.forgetRequests();
      simulated.server.failing("ListObjectVersions", status, code, Integer.MAX_VALUE);

      for (UUID keyRef : List.of(absent, written)) {
        assertThatThrownBy(() -> destroy(worm, keyRef, DestructionReason.CONTROLLER))
            .isInstanceOf(KeyDestructionPendingException.class);
      }

      assertThat(simulated.server.count("PutObject")).isZero();
      assertThat(fixture.keyPresent(absent)).isTrue();
      assertThat(fixture.mainTombstone(absent)).isEmpty();
      simulated.server.healthy();
      assertThat(destroy(worm, written, DestructionReason.CONTROLLER).tombstone())
          .isEqualTo(first.tombstone());
      destroy(worm, absent, DestructionReason.CONTROLLER);
      assertOneWriteAndNoAlert(simulated, worm, absent);
      assertPasses(verifier(worm, new SimpleMeterRegistry()).verify(), written);
    }
  }

  /** Duas destruições ao mesmo tempo: a outra grava entre a leitura e a gravação desta. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aConcurrentDestructionKeepsTheFirstTombstoneAndOnlyTheConditionAvoidsTheSecondVersion(
      boolean conditional) throws Exception {
    try (SimulatedWorm simulated = SimulatedWorm.start(CLOCK)) {
      WormPort worm = conditional ? simulated.conditional() : simulated.unconditional();
      UUID keyRef = newKey();
      Tombstone rival = tombstone(keyRef);
      String key = TombstoneWormKeys.of(KeyEnvironment.PRODUCTION, keyRef);
      simulated.server.beforeNextWrite(
          () -> simulated.server.write(simulated.production, key, WormTombstones.content(rival)));

      DestructionReport report = destroy(worm, keyRef, DestructionReason.RETENTION);

      assertThat(report.tombstone()).isEqualTo(rival);
      DestructionVerifier.Report verified = verifier(worm, new SimpleMeterRegistry()).verify();
      if (conditional) {
        assertPasses(verified, keyRef);
      } else {
        assertOnlyIn(verified, keyRef, Alert.ANCHOR_EXTRA_VERSION);
      }
    }
  }

  // Saída e extensão

  @Test
  void metricHasOneSeriesPerAlertWithoutKeyRefAndAnExtraCheckAddsFindings() throws Exception {
    UUID control = destroyedByTheFourSteps();
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    UUID flagged = UUID.randomUUID();
    DestructionVerifier withCheck =
        new DestructionVerifier(
            new JdbcSignerKeyRepository(fixture.keystoreApp()),
            new JdbcSignerKeyTombstoneRepository(fixture.worker()),
            fixture.worm(),
            registry,
            CLOCK,
            List.of(main -> Map.of(Alert.KEY_DESTRUCTION_INCOMPLETE, Set.of(flagged))));

    DestructionVerifier.Report report = withCheck.verify();

    assertThat(report.of(Alert.KEY_DESTRUCTION_INCOMPLETE)).contains(flagged);
    assertPasses(report, control);
    List<String> tags = new ArrayList<>();
    for (Meter meter : registry.getMeters()) {
      meter.getId().getTags().forEach(tag -> tags.add(tag.getKey() + "=" + tag.getValue()));
    }
    assertThat(tags)
        .contains(
            "alert=destroyed_key_present",
            "alert=key_destruction_incomplete",
            "alert=anchor_extra_version")
        .noneMatch(tag -> tag.contains(control.toString()) || tag.contains(flagged.toString()));
    assertThat(
            registry
                .get(DestructionVerifier.FINDINGS_METRIC)
                .tag("alert", "key_destruction_incomplete")
                .gauge()
                .value())
        .isEqualTo(report.of(Alert.KEY_DESTRUCTION_INCOMPLETE).size());
  }

  @Test
  void theWorkerRunsTheVerifierDailyAndTheRewriteRoundsEveryFifteenMinutesUnderShedLock()
      throws Exception {
    for (var entry :
        Map.of(
                "verifyDestructions",
                Duration.ofDays(1),
                "rewriteSignerKeys",
                Duration.ofMinutes(15))
            .entrySet()) {
      var declared = KeyMaintenanceSchedules.class.getMethod(entry.getKey());
      Scheduled scheduled = declared.getAnnotation(Scheduled.class);
      SchedulerLock lock = declared.getAnnotation(SchedulerLock.class);
      assertThat(scheduled).as(entry.getKey()).isNotNull();
      assertThat(lock).as(entry.getKey()).isNotNull();
      assertThat(scheduled.zone()).isEqualTo("UTC");
      String cron = scheduled.cron().replaceAll("^\\$\\{[^:]+:(.*)}$", "$1");
      CronExpression expression = CronExpression.parse(cron);
      var first = expression.next(java.time.ZonedDateTime.parse("2026-12-12T00:00:00Z"));
      var second = expression.next(first);
      assertThat(Duration.between(first, second)).as(entry.getKey()).isEqualTo(entry.getValue());
    }
  }
}
