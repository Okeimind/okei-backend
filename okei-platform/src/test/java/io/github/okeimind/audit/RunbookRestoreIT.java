package io.github.okeimind.audit;

import static io.github.okeimind.audit.AuditFixtures.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditFixtures.StoredEvent;
import io.github.okeimind.audit.AuditFixtures.Tenant;
import io.github.okeimind.audit.internal.KeyDestroyedEventHook;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.Pitr;
import io.github.okeimind.privacy.DestructionActor;
import io.github.okeimind.privacy.DestructionFixture;
import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.DestructionScopeResolver;
import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.privacy.DestructionVerifier.Alert;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.TestMasterKeys;
import io.github.okeimind.privacy.TombstoneUnion;
import io.github.okeimind.privacy.crypto.SignerKeyUnavailableException;
import io.github.okeimind.privacy.crypto.TrailAttacker;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.UuidV7Generator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * Executa o runbook de restauração depois do expurgo ({@code
 * docs/runbooks/restauracao-pos-expurgo.md}): os comandos de shell e as consultas SQL saem do
 * próprio arquivo, e a união e o verificador são os beans do {@code worker} real, subido sobre os
 * bancos restaurados. A restauração é PITR de verdade, com backup-base e WAL arquivado. O {@code
 * RunbookDocsTest} confere que os trechos em Java do runbook são os desta classe.
 *
 * <p>O resolvedor do signatário é um duplo que lê a tabela {@code signer}: o do módulo dos
 * envelopes ainda não existe, e com o padrão da aplicação o evento não é refeito.
 *
 * <p>Roda com o relógio em segundo inteiro, em {@code .500} e em microssegundos: o instante da
 * destruição entra na lápide, que a união compara entre as fontes, e no hash dos eventos.
 */
@ParameterizedClass(name = "relógio em {0}")
@ValueSource(
    strings = {"2026-12-12T21:00:00Z", "2026-12-12T21:00:00.500Z", "2026-12-12T21:00:00.123456Z"})
class RunbookRestoreIT {

  private static final String POINT = "before_purge";

  @Parameter String start;

  private final MutableClock clock = new MutableClock(Instant.EPOCH, ZoneOffset.UTC);
  private final Runbook runbook = Runbook.read();

  @BeforeEach
  void setTheClock() {
    clock.set(Instant.parse(start));
  }

  /**
   * Só o principal volta para antes da destruição: os HMACs e a coluna cifrada voltam, a chave não.
   * A força bruta continua sem achar valor, e a união devolve ao principal a lápide e o evento.
   */
  @Test
  void mainRestoredAloneStaysIrreversibleAndGetsTheTombstoneAndTheEventBack(@TempDir Path directory)
      throws Exception {
    try (Lab lab = new Lab(directory)) {
      ProofSigner purged = lab.signer();
      ProofSigner kept = lab.signer();
      lab.backup();
      Map<PersonalField, String> stored;
      try (Connection main = lab.fixture.main().admin();
          Connection keystore = lab.fixture.keystore().admin()) {
        stored = purged.storedHmacs(main);
        assertThat(ProofSigner.bruteForce(stored, attackerSubkeys(lab, keystore)))
            .as("controle positivo, antes da destruição")
            .isEqualTo(purged.values());
      }
      lab.purge(purged, null);
      lab.archive();
      String restoredMain = lab.mainPitr.restore(POINT, "okei");

      try (Connection main = admin(lab.main, restoredMain);
          Connection keystore = lab.fixture.keystore().admin()) {
        assertThat(destroyedEvents(main, purged)).as("o evento sumiu na restauração").isEmpty();
        assertThat(purged.storedHmacs(main)).as("os HMACs voltaram iguais").isEqualTo(stored);
        assertThat(ProofSigner.bruteForce(stored, attackerSubkeys(lab, keystore))).isEmpty();
        assertThatThrownBy(() -> purged.decrypt(main, lab.freshKeys(), "phone_enc"))
            .isInstanceOf(SignerKeyUnavailableException.class);
        assertThat(kept.decrypt(main, lab.freshKeys(), "phone_enc"))
            .isEqualTo(kept.values().get(PersonalField.PHONE));
      }

      try (Worker worker = lab.worker(restoredMain, lab.keystore.getJdbcUrl())) {
        DestructionVerifier.Report before = worker.verify();
        assertThat(before.passed()).as("antes da união, o verificador reprova").isFalse();
        assertThat(before.of(Alert.DESTROYED_KEY_PRESENT)).isEmpty();
        assertThat(before.of(Alert.KEY_DESTRUCTION_INCOMPLETE))
            .as("e aponta a lápide que falta no principal")
            .containsExactly(purged.keyRef());

        UUID operator = UUID.randomUUID();
        TombstoneUnion.UnionReport report = worker.unite(operator);

        assertThat(report.complete()).isTrue();
        assertThat(report.deletedFromKeystore()).isEmpty();
        assertThat(report.mainCompleted()).containsExactly(purged.keyRef());
        assertThat(report.withoutSigner()).isEmpty();
        assertTheOperatorRedidTheEvent(lab.main, restoredMain, purged, operator);
        assertThat(worker.verify().passed()).as("os quatro itens").isTrue();
      }
    }
  }

  /**
   * Os dois bancos voltam para antes da destruição: a chave volta e decifra, e o verificador
   * reprova. Os cinco passos do runbook a apagam de novo, com a lápide e o evento no principal, e o
   * verificador passa. Um signatário criado depois do ponto fica sem evento e reprova no item que a
   * repetição não corrige.
   */
  @Test
  void runbookOverACombinedRestoreDeletesTheKeyAgainAndTheVerifierPasses(@TempDir Path directory)
      throws Exception {
    try (Lab lab = new Lab(directory)) {
      ProofSigner purged = lab.signer();
      ProofSigner kept = lab.signer();
      lab.backup();
      lab.purge(purged, null);
      lab.archive();
      String restoredMain = lab.mainPitr.restore(POINT, "okei");
      Transcript transcript = new Transcript();

      // Passo 1
      String restoredKeystore = lab.restoreTheKeystoreByTheRunbook(runbook, transcript);

      try (Connection main = admin(lab.main, restoredMain);
          Connection keystore = admin(lab.keystore, restoredKeystore)) {
        KeyService restoredKeys = lab.keysOn(restoredKeystore);
        assertThat(purged.decrypt(main, restoredKeys, "email_enc"))
            .as("a chave destruída voltou e abre o dado")
            .isEqualTo(purged.values().get(PersonalField.EMAIL));
        assertThat(ProofSigner.bruteForce(purged.storedHmacs(main), attackerSubkeys(lab, keystore)))
            .isEqualTo(purged.values());

        // Passo 2
        assertThat(transcript.sql(keystore, runbook.sql(2).get(0))).isEmpty();
        assertThat(transcript.sql(main, runbook.sql(2).get(1))).isEmpty();
        assertThat(transcript.shell(runbook.shell(2).getFirst(), Map.of("WORM", lab.wormPath())))
            .singleElement()
            .asString()
            .endsWith("tombstones/production/" + purged.keyRef());

        try (Worker worker = lab.worker(restoredMain, restoredKeystore)) {
          assertThat(worker.verify().of(Alert.DESTROYED_KEY_PRESENT))
              .as("sem a união, o verificador aponta a chave que voltou")
              .containsExactly(purged.keyRef());

          // Passos 3 e 4
          UUID operator = UUID.randomUUID();
          TombstoneUnion.UnionReport report = worker.unite(operator);
          transcript.report(report);

          assertThat(report.complete()).isTrue();
          assertThat(report.deletedFromKeystore()).containsExactly(purged.keyRef());
          assertThat(report.logCompleted()).containsExactly(purged.keyRef());
          assertThat(report.mainCompleted()).containsExactly(purged.keyRef());
          assertThat(report.withoutSigner()).isEmpty();
          assertThat(transcript.sql(keystore, runbook.sql(3).getFirst())).containsExactly("0");
          assertThat(transcript.sql(main, runbook.sql(4).getFirst()))
              .containsExactly(purged.keyRef() + " | data_subject | operator | " + operator);
          assertTheOperatorRedidTheEvent(lab.main, restoredMain, purged, operator);

          // Passo 5
          DestructionVerifier.Report verified = worker.verify();
          transcript.verified(verified);
          assertThat(verified.passed()).as("os quatro itens").isTrue();
          assertThat(
                  ProofSigner.bruteForce(purged.storedHmacs(main), attackerSubkeys(lab, keystore)))
              .isEmpty();
          assertThat(kept.decrypt(main, lab.keysOn(restoredKeystore), "email_enc"))
              .isEqualTo(kept.values().get(PersonalField.EMAIL));
          transcript.save();

          assertASignerCreatedAfterThePointNeedsInvestigation(lab, worker);
        }
      }
    }
  }

  /**
   * Queda logo depois da lápide na WORM, sem restauração: a chave continua no keystore. Os passos 2
   * a 5 completam as três fontes, com o operador como ator do evento.
   */
  @Test
  void runbookAfterACrashRightAfterTheWormCompletesTheThreeSources(@TempDir Path directory)
      throws Exception {
    try (Lab lab = new Lab(directory)) {
      ProofSigner purged = lab.signer();
      assertThatThrownBy(() -> lab.purge(purged, "WORM_WRITTEN"))
          .hasMessage("crash after WORM_WRITTEN");
      Transcript transcript = new Transcript();

      try (Connection main = lab.fixture.main().admin();
          Connection keystore = lab.fixture.keystore().admin();
          Worker worker = lab.worker(lab.main.getJdbcUrl(), lab.keystore.getJdbcUrl())) {
        assertThat(transcript.sql(keystore, runbook.sql(2).get(0))).isEmpty();
        assertThat(transcript.sql(main, runbook.sql(2).get(1))).isEmpty();
        assertThat(lab.fixture.keyPresent(purged.keyRef())).isTrue();
        assertThat(worker.verify().of(Alert.DESTROYED_KEY_PRESENT))
            .containsExactly(purged.keyRef());

        UUID operator = UUID.randomUUID();
        TombstoneUnion.UnionReport report = worker.unite(operator);

        assertThat(report.complete()).isTrue();
        assertThat(report.deletedFromKeystore()).containsExactly(purged.keyRef());
        assertThat(transcript.sql(keystore, runbook.sql(3).getFirst())).containsExactly("0");
        assertThat(transcript.sql(keystore, runbook.sql(2).get(0))).hasSize(1);
        assertThat(transcript.sql(main, runbook.sql(2).get(1))).hasSize(1);
        assertTheOperatorRedidTheEvent(lab.main, lab.main.getJdbcUrl(), purged, operator);
        assertThat(worker.verify().passed()).as("os quatro itens").isTrue();
      }
    }
  }

  private static void assertASignerCreatedAfterThePointNeedsInvestigation(Lab lab, Worker worker)
      throws SQLException {
    ProofSigner later = lab.signer();
    lab.purge(later, null);

    TombstoneUnion.UnionReport report = worker.unite(UUID.randomUUID());

    assertThat(report.complete()).isTrue();
    assertThat(report.withoutSigner()).containsExactly(later.keyRef());
    DestructionVerifier.Report verified = worker.verify();
    assertThat(verified.of(Alert.DESTROYED_KEY_PRESENT)).isEmpty();
    assertThat(verified.of(Alert.KEY_DESTRUCTION_INCOMPLETE)).containsExactly(later.keyRef());
    assertThat(verified.toInvestigate(Alert.KEY_DESTRUCTION_INCOMPLETE))
        .containsExactly(later.keyRef());
    worker.unite(UUID.randomUUID());
    assertThat(worker.verify().passed()).as("repetir a união não corrige").isFalse();
  }

  private static void assertTheOperatorRedidTheEvent(
      PostgreSQLContainer container, String url, ProofSigner signer, UUID operator)
      throws SQLException {
    try (Connection main = admin(container, url)) {
      assertThat(destroyedEvents(main, signer))
          .singleElement()
          .satisfies(
              event -> assertThat(event.actorType()).isEqualTo(ActorType.OPERATOR),
              event -> assertThat(event.actorId()).isEqualTo(operator.toString()),
              event -> assertThat(event.payload()).contains(signer.keyRef().toString()));
    }
  }

  private static List<StoredEvent> destroyedEvents(Connection main, ProofSigner signer)
      throws SQLException {
    return AuditFixtures.events(main, PRODUCTION, signer.envelope()).stream()
        .filter(event -> event.type().equals(AuditEventTypes.SIGNER_KEY_DESTROYED))
        .toList();
  }

  private static List<byte[]> attackerSubkeys(Lab lab, Connection keystore) throws SQLException {
    return TrailAttacker.trailSubkeys(keystore, lab.fixture.kms());
  }

  private static Connection admin(PostgreSQLContainer container, String url) throws SQLException {
    return DriverManager.getConnection(url, container.getUsername(), container.getPassword());
  }

  // Montagem

  /** Par de bancos com PITR, a WORM local, a aplicação que grava e a que destrói. */
  private final class Lab implements AutoCloseable {

    final PostgreSQLContainer main = Pitr.archiving(MigratedPostgres.newContainer());
    final PostgreSQLContainer keystore = Pitr.archiving(KeystorePostgres.newContainer());
    final Pitr mainPitr = new Pitr(main);
    final Pitr keystorePitr = new Pitr(keystore);
    final DestructionFixture fixture;
    private final TestMasterKeys.MasterKey masterKey;
    private final KeyService keys;
    private final AuditApp api;
    private final AuditApp purger;
    private final Tenant tenant;

    Lab(Path directory) throws SQLException {
      main.start();
      keystore.start();
      masterKey = TestMasterKeys.write(directory);
      fixture =
          DestructionFixture.start(
              MigratedPostgres.migrate(main),
              KeystorePostgres.migrate(keystore),
              masterKey.kms(),
              directory.resolve("worm"));
      // A senha de cada papel vai no backup-base: depois da restauração não dá para trocá-la
      fixture.keystore().passwordOf("ks_maintainer");
      keys = fixture.keyService(clock);
      api = AuditApp.start(main, fixture.main(), "app_api", 2);
      purger = AuditApp.start(main, fixture.main(), "app_worker", 2);
      api.clock().set(clock.instant());
      purger.clock().set(clock.instant());
      tenant =
          AuditFixtures.account(
              fixture.main(), AuditFixtures.organization(fixture.main()), PRODUCTION);
    }

    ProofSigner signer() throws SQLException {
      return ProofSigner.create(api, fixture.main(), tenant, keys);
    }

    /** Backup-base dos dois bancos e o ponto de restauração. */
    void backup() throws SQLException {
      mainPitr.baseBackup();
      keystorePitr.baseBackup();
      mainPitr.restorePoint(POINT);
      keystorePitr.restorePoint(POINT);
    }

    void archive() throws SQLException, InterruptedException {
      mainPitr.archiveCurrentWal();
      keystorePitr.archiveCurrentWal();
    }

    /** Destruição pelo caminho real, com o evento; com {@code failAfter}, cai depois do passo. */
    void purge(ProofSigner signer, @Nullable String failAfter) {
      UUID officer = UUID.randomUUID();
      ActorContext.run(
          AuditActor.panelUser(officer),
          () ->
              fixture
                  .destruction(
                      keys,
                      purger.context().getBean(DataSource.class),
                      purger.tenants(),
                      ProofSigner.resolver(adminOf(main, main.getJdbcUrl())),
                      new KeyDestroyedEventHook(purger.trail()),
                      failAfter)
                  .destroy(
                      signer.keyRef(),
                      KeyEnvironment.PRODUCTION,
                      DestructionReason.DATA_SUBJECT,
                      clock.instant(),
                      new DestructionActor("panel_user", officer, null)));
    }

    KeyService freshKeys() throws SQLException {
      return keysOn(keystore.getJdbcUrl());
    }

    /** Serviço de chaves novo, sem cache, sobre o keystore da URL. */
    KeyService keysOn(String url) throws SQLException {
      PGSimpleDataSource app = new PGSimpleDataSource();
      app.setUrl(url);
      app.setUser("ks_app");
      app.setPassword(fixture.keystore().passwordOf("ks_app"));
      return new KeyService(
          new io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository(app),
          fixture.kms(),
          clock);
    }

    String wormPath() {
      return fixture.wormDirectory().toString();
    }

    /** Passo 1: os comandos do runbook, num arquivo, rodados no contêiner do keystore. */
    String restoreTheKeystoreByTheRunbook(Runbook runbook, Transcript transcript) throws Exception {
      int port = Pitr.RESTORE_PORTS[0];
      String script =
          "set -euo pipefail\n"
              + ("BASE_BACKUP=" + Pitr.BASE + "\n")
              + ("WAL_ARCHIVE=" + Pitr.ARCHIVE + "\n")
              + "RESTORED=/tmp/pitr/by-the-runbook\n"
              + ("RESTORE_POINT=" + POINT + "\n")
              + ("RESTORED_PORT=" + port + "\n")
              + runbook.shell(1).getFirst();
      Path file = Files.createTempFile("okei-runbook", ".sh");
      Files.writeString(file, script);
      keystore.copyFileToContainer(
          MountableFile.forHostPath(file, 0755), "/tmp/runbook-restore.sh");
      Files.delete(file);
      ExecResult result =
          keystore.execInContainerWithUser("postgres", "bash", "/tmp/runbook-restore.sh");
      assertThat(result.getExitCode()).as(result.getStderr()).isZero();
      transcript.shellOutput(runbook.shell(1).getFirst(), result.getStdout());
      String url =
          "jdbc:postgresql://"
              + keystore.getHost()
              + ":"
              + keystore.getMappedPort(port)
              + "/"
              + KeystorePostgres.DATABASE;
      try (Connection restored = admin(keystore, url)) {
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        String query = runbook.sql(1).getFirst();
        while (!Transcript.rows(restored, query).equals(List.of("f"))) {
          if (System.nanoTime() > deadline) {
            throw new IllegalStateException("restored keystore was not promoted in time");
          }
          Thread.sleep(50);
        }
        transcript.sql(restored, query);
      }
      return url;
    }

    /** O {@code worker} real, com a fila desligada, sobre os bancos das URLs. */
    Worker worker(String mainUrl, String keystoreUrl) throws SQLException {
      DestructionScopeResolver resolver = ProofSigner.resolver(adminOf(main, mainUrl));
      return new Worker(
          new SpringApplicationBuilder(WorkerApplication.class)
              .profiles("worker", "test")
              .initializers(context -> {
                context.getBeanFactory().registerSingleton("clock", clock);
                context.getBeanFactory().registerSingleton("destructionScopeResolver", resolver);
              })
              .web(WebApplicationType.NONE)
              .bannerMode(Banner.Mode.OFF)
              .run(
                  "--spring.autoconfigure.exclude=",
                  "--spring.flyway.enabled=false",
                  "--spring.datasource.url=" + mainUrl,
                  "--spring.datasource.username=app_worker",
                  "--spring.datasource.password=" + fixture.main().passwordOf("app_worker"),
                  "--okei.environment=test",
                  "--okei.jobs.enabled=false",
                  "--okei.kms.local.master-key-file=" + masterKey.file(),
                  "--okei.worm.local.directory=" + wormPath(),
                  "--okei.keystore.datasource.url=" + keystoreUrl,
                  "--okei.keystore.datasource.username=ks_app",
                  "--okei.keystore.datasource.password=" + fixture.keystore().passwordOf("ks_app"),
                  "--okei.keystore.maintenance.username=ks_maintainer",
                  "--okei.keystore.maintenance.password="
                      + fixture.keystore().passwordOf("ks_maintainer")));
    }

    private static DataSource adminOf(PostgreSQLContainer container, String url) {
      PGSimpleDataSource admin = new PGSimpleDataSource();
      admin.setUrl(url);
      admin.setUser(container.getUsername());
      admin.setPassword(container.getPassword());
      return admin;
    }

    @Override
    public void close() {
      api.close();
      purger.close();
      main.close();
      keystore.close();
    }
  }

  /** A aplicação do {@code worker} com as duas operações que o runbook chama. */
  private record Worker(ConfigurableApplicationContext context) implements AutoCloseable {

    TombstoneUnion.UnionReport unite(UUID operator) {
      TombstoneUnion union = context.getBean(TombstoneUnion.class);
      TombstoneUnion.UnionReport report =
          ActorContext.call(
              AuditActor.operator(operator),
              () -> union.apply(new DestructionActor("operator", operator, null)));
      return report;
    }

    DestructionVerifier.Report verify() {
      DestructionVerifier verifier = context.getBean(DestructionVerifier.class);
      DestructionVerifier.Report verified = verifier.verify();
      return verified;
    }

    @Override
    public void close() {
      context.close();
    }
  }

  /** Worker sem trava distribuída: nenhuma tarefa agendada pega a trava durante o teste. */
  @EnableAutoConfiguration
  static class WorkerApplication {

    @Bean
    UuidV7Generator uuidV7Generator(Clock clock) {
      return new UuidV7Generator(clock);
    }

    @Bean
    LockProvider testLockProvider() {
      return configuration -> Optional.empty();
    }
  }

  /** Comandos rodados e as saídas, gravados em {@code target/} para o registro do runbook. */
  private static final class Transcript {

    private final StringBuilder text = new StringBuilder();

    List<String> sql(Connection connection, String query) throws SQLException {
      List<String> rows = rows(connection, query);
      text.append("> ").append(query.strip()).append('\n');
      rows.forEach(row -> text.append(row).append('\n'));
      text.append("(").append(rows.size()).append(" linhas)\n\n");
      return rows;
    }

    static List<String> rows(Connection connection, String query) throws SQLException {
      List<String> rows = new ArrayList<>();
      try (Statement statement = connection.createStatement();
          ResultSet result = statement.executeQuery(query)) {
        int columns = result.getMetaData().getColumnCount();
        while (result.next()) {
          List<String> values = new ArrayList<>();
          for (int i = 1; i <= columns; i++) {
            values.add(result.getString(i));
          }
          rows.add(String.join(" | ", values));
        }
      }
      return rows;
    }

    /** Roda o comando na máquina do teste, com as variáveis dadas, e devolve as linhas. */
    List<String> shell(String command, Map<String, String> variables)
        throws IOException, InterruptedException {
      ProcessBuilder builder = new ProcessBuilder("bash", "-c", command).redirectErrorStream(true);
      builder.environment().putAll(variables);
      Process process = builder.start();
      String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
      assertThat(process.exitValue()).as(output).isZero();
      for (String value : variables.values()) {
        output = output.replace(value, "$WORM");
      }
      shellOutput(command, output);
      return output.lines().toList();
    }

    void shellOutput(String command, String output) {
      command.strip().lines().forEach(line -> text.append("$ ").append(line).append('\n'));
      text.append(output.strip()).append("\n\n");
    }

    void report(TombstoneUnion.UnionReport report) {
      text.append("união: deletedFromKeystore=").append(report.deletedFromKeystore());
      text.append("\n  logCompleted=").append(report.logCompleted());
      text.append("\n  wormCompleted=").append(report.wormCompleted());
      text.append("\n  mainCompleted=").append(report.mainCompleted());
      text.append("\n  withoutSigner=").append(report.withoutSigner());
      text.append("\n  complete()=").append(report.complete()).append("\n\n");
    }

    void verified(DestructionVerifier.Report verified) {
      text.append("verificador: passed()=").append(verified.passed()).append('\n');
    }

    void save() throws IOException {
      Path target = Path.of(System.getProperty("basedir", "."), "target", "runbook-transcript.txt");
      Files.createDirectories(target.getParent());
      Files.writeString(target, text);
    }
  }
}
