package io.github.okeimind.audit.anchor;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.verify.ScopeSelection;
import io.github.okeimind.audit.verify.TestStamps;
import io.github.okeimind.audit.verify.VerificationReport;
import io.github.okeimind.audit.verify.VerifierOptions;
import io.github.okeimind.audit.verify.VerifyDatabase;
import io.github.okeimind.shared.ControlRuns;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.tsa.StoredTimestampVerifier;
import io.github.okeimind.shared.adapters.tsa.TsaProperties;
import io.github.okeimind.shared.adapters.tsa.TsaTimestampAdapter;
import io.github.okeimind.shared.adapters.worm.LocalWormAdapter;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import io.github.okeimind.shared.outbound.TestOutbound;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.util.unit.DataSize;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Montagem dos testes da âncora com banco: as migrações reais e o {@code append} real ({@link
 * VerifyDatabase}, que também é o atacante e o verificador da cadeia), o job com o papel {@code
 * app_worker} num pool próprio, a {@code TimestampPort} real contra uma TSA do {@code
 * okei-devtools} por ambiente no loopback, e a WORM local num diretório temporário novo a cada
 * {@link #reset}. Todos com o mesmo relógio simulado.
 */
public final class AnchorRig implements AutoCloseable {

  public static final String PRODUCTION = VerifyDatabase.PRODUCTION;
  public static final String SANDBOX = VerifyDatabase.SANDBOX;

  public final VerifyDatabase db;
  final AnchorTsa productionTsa;
  final AnchorTsa sandboxTsa;
  final TsaTimestampAdapter timestamps;

  /** Métricas da âncora, novas a cada {@link #reset}; as da TSA ficam em outro registro. */
  public SimpleMeterRegistry registry = new SimpleMeterRegistry();

  AnchorMetrics metrics;
  private final List<HikariDataSource> pools = new ArrayList<>();
  final HikariDataSource worker;
  public WormPort worm;
  Path wormDirectory;

  /** Conferência do carimbo guardado com as âncoras de cada ambiente da porta. */
  final StoredTimestampVerifier stamps;

  /**
   * Regra do modo compliance da verificação completa e da conferência diária: dez anos de prazo, e
   * o modo simulado da WORM local aceito, como no modo local.
   */
  public WormCompliance compliance = new WormCompliance(Duration.ofDays(3650), true);

  private AnchorRig(PostgreSQLContainer postgres) throws SQLException {
    db = VerifyDatabase.start(postgres);
    metrics = new AnchorMetrics(registry, db.clock);
    AnchorTestPki pki = AnchorTestPki.get();
    productionTsa = new AnchorTsa(pki.production, pki.foreign, db.clock);
    sandboxTsa = new AnchorTsa(pki.sandbox, pki.foreign, db.clock);
    timestamps =
        TsaTimestampAdapter.create(
            new TsaProperties(
                Duration.ofMinutes(5),
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
                32,
                128,
                DataSize.ofKilobytes(256),
                Duration.ofMinutes(10),
                endpoint(productionTsa, pki.anchorOf(pki.production)),
                endpoint(sandboxTsa, pki.anchorOf(pki.sandbox))),
            db.clock,
            new SimpleMeterRegistry(),
            TestOutbound.localMode().build());
    worker = workerPool(4);
    worm = newLocalWorm();
    stamps = StoredTimestampVerifier.of(timestamps);
  }

  public static AnchorRig start(PostgreSQLContainer postgres) throws SQLException {
    return new AnchorRig(postgres);
  }

  private static TsaProperties.Endpoint endpoint(AnchorTsa tsa, String anchor) {
    return new TsaProperties.Endpoint(tsa.uri().toString(), List.of(anchor), null, null, null);
  }

  /** Pool do {@code app_worker}, o papel do job. */
  HikariDataSource workerPool(int size) throws SQLException {
    HikariDataSource pool = new HikariDataSource();
    pool.setJdbcUrl(db.database.container().getJdbcUrl());
    pool.setUsername("app_worker");
    pool.setPassword(db.database.passwordOf("app_worker"));
    pool.setMaximumPoolSize(size);
    pool.setMinimumIdle(0);
    pool.setConnectionTimeout(Duration.ofSeconds(5).toMillis());
    pools.add(pool);
    return pool;
  }

  WormPort newLocalWorm() {
    try {
      wormDirectory = Files.createTempDirectory("okei-anchor-worm");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return new LocalWormAdapter(wormDirectory);
  }

  /** Banco sem trilha, checkpoints e paradas, WORM nova, TSAs normais e relógio no início. */
  public void reset() throws SQLException {
    db.attack(admin -> {
      try (Statement statement = admin.createStatement()) {
        statement.execute("DELETE FROM public.audit_anchor_halt_ack");
        statement.execute("DELETE FROM public.audit_anchor_halt");
        statement.execute("DELETE FROM public.audit_checkpoint_leaf");
        statement.execute("DELETE FROM public.audit_checkpoint");
        statement.execute("DELETE FROM public.audit_event");
        statement.execute("DELETE FROM public.control_run");
        statement.execute("DELETE FROM public.audit_chain");
      }
      return null;
    });
    db.clock.set(VerifyDatabase.START);
    registry = new SimpleMeterRegistry();
    metrics = new AnchorMetrics(registry, db.clock);
    productionTsa.reset();
    sandboxTsa.reset();
    worm = newLocalWorm();
    compliance = new WormCompliance(Duration.ofDays(3650), true);
  }

  /** Verificação completa do ambiente contra a WORM da montagem, pelo administrador. */
  public VerificationReport verifyWithWorm(String environment) throws SQLException {
    return verifyWithWorm(environment, WormVerifier.Controls.ALL);
  }

  /** Verificação completa com controles desligados (controle negativo dos testes). */
  VerificationReport verifyWithWorm(String environment, WormVerifier.Controls controls)
      throws SQLException {
    return db.readOnly(connection ->
        WormVerifier.over(
                connection,
                worm,
                stamps,
                compliance,
                VerifierOptions.defaults(),
                db.clock,
                controls)
            .verify(environment, ScopeSelection.all()));
  }

  /**
   * Verificação completa com a comparação com a WORM desligada: o que sobra é o modo só com o banco
   * mais a conferência do carimbo. É o controle negativo dos ataques que só a WORM pega.
   */
  public VerificationReport verifyWithoutTheComparison(String environment) throws SQLException {
    return verifyWithWorm(
        environment,
        new WormVerifier.Controls(false, true, true, true, true, true, true, true, true));
  }

  /** Conferência diária sobre a WORM da montagem, com o papel do job. */
  public AnchorConference conference() {
    return new AnchorConference(
        new JdbcAnchorStore(worker),
        worm,
        compliance,
        VerifierOptions.defaults().gapLimit(),
        db.clock,
        metrics,
        new ControlRuns(worker, db.clock));
  }

  public Checkpointer checkpointer() {
    return checkpointer(Checkpointer.Hooks.NONE);
  }

  Checkpointer checkpointer(Checkpointer.Hooks hooks) {
    return checkpointer(worker, hooks);
  }

  Checkpointer checkpointer(javax.sql.DataSource dataSource, Checkpointer.Hooks hooks) {
    return new Checkpointer(
        new JdbcAnchorStore(dataSource), worm, timestamps, db.clock, metrics, hooks);
  }

  /** Um envelope com {@code events} eventos no ambiente, pelo {@code append} real. */
  public AuditScope envelopeWithEvents(String environment, int events) throws SQLException {
    VerifyDatabase.Tenant tenant = db.account(db.organization(), environment);
    AuditScope scope = db.envelope(tenant);
    db.appendMany(tenant, scope, events);
    tenants.put(scope, tenant);
    return scope;
  }

  /** Mais eventos no escopo criado por {@link #envelopeWithEvents}. */
  public void append(AuditScope scope, int events) {
    db.appendMany(tenants.get(scope), scope, events);
  }

  private final Map<AuditScope, VerifyDatabase.Tenant> tenants = new java.util.HashMap<>();

  /** O checkpoint gravado no banco, lido pelo administrador. */
  public Optional<StoredCheckpoint> row(String environment, long id) throws SQLException {
    return new JdbcAnchorStore(adminDataSource()).checkpoint(environment, id);
  }

  /** Ids dos checkpoints do ambiente no banco, em ordem. */
  public List<Long> ids(String environment) throws SQLException {
    List<Long> ids = new ArrayList<>();
    try (Connection admin = db.database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT id FROM public.audit_checkpoint WHERE environment = ? ORDER BY id")) {
      statement.setString(1, environment);
      try (ResultSet row = statement.executeQuery()) {
        while (row.next()) {
          ids.add(row.getLong(1));
        }
      }
    }
    return ids;
  }

  /** Paradas do ambiente, reconhecidas ou não, em ordem: motivo e id do checkpoint. */
  public List<String> halts(String environment) throws SQLException {
    List<String> halts = new ArrayList<>();
    try (Connection admin = db.database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT reason || ' ' || checkpoint_id FROM public.audit_anchor_halt"
                    + " WHERE environment = ? ORDER BY halted_at, id")) {
      statement.setString(1, environment);
      try (ResultSet row = statement.executeQuery()) {
        while (row.next()) {
          halts.add(row.getString(1));
        }
      }
    }
    return halts;
  }

  /** Reconhecimento de todas as paradas do ambiente, pela credencial administrativa. */
  public void acknowledge(String environment) throws SQLException {
    try (Connection admin = db.database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO public.audit_anchor_halt_ack (environment, halt_id, operator_id,"
                    + " acknowledged_at) SELECT h.environment, h.id, gen_random_uuid(), ?"
                    + " FROM public.audit_anchor_halt h WHERE h.environment = ? AND NOT EXISTS"
                    + " (SELECT 1 FROM public.audit_anchor_halt_ack a WHERE a.environment ="
                    + " h.environment AND a.halt_id = h.id)")) {
      statement.setTimestamp(1, java.sql.Timestamp.from(db.clock.instant()));
      statement.setString(2, environment);
      statement.executeUpdate();
    }
  }

  /** Apaga o checkpoint e as folhas, como o atacante, com os gatilhos desligados. */
  public void deleteCheckpoint(String environment, long id) throws SQLException {
    db.attack(admin -> {
      VerifyDatabase.deleteCheckpoint(admin, environment, id);
      return null;
    });
  }

  /** Bytes da versão mais antiga da chave do checkpoint. */
  public byte[] wormObject(String environment, long id) {
    String key = CheckpointWorm.key(environment, id);
    return worm.read(key, worm.versions(key).getFirst()).orElseThrow();
  }

  /** Carimbos da mesma TSA de {@code production}, com o relógio que o atacante escolher. */
  public TestStamps productionStamps() {
    return TestStamps.of(AnchorTestPki.get().production);
  }

  /** Chave do checkpoint na WORM. */
  public static String wormKey(String environment, long id) {
    return CheckpointWorm.key(environment, id);
  }

  /**
   * A linha passa a apontar a chave do id e a versão dada, como o atacante faz. Sem isso, a linha
   * refeita pelo montador dos testes difere da WORM só pelo identificador da versão.
   */
  public void pointRowTo(String environment, long id, String version) throws SQLException {
    db.attack(admin ->
        VerifyDatabase.exec(
            admin,
            "UPDATE public.audit_checkpoint SET worm_key = ?, worm_version_id = ?"
                + " WHERE environment = ? AND id = ?",
            wormKey(environment, id),
            version,
            environment,
            id));
  }

  /** Grava a linha do banco como segunda versão da chave dela e devolve a versão nova. */
  public String appendRowAsNewVersion(VersionAppendingWorm versioned, String environment, long id)
      throws SQLException {
    return versioned.appendVersion(
        wormKey(environment, id), CheckpointObject.encode(row(environment, id).orElseThrow()));
  }

  private HikariDataSource adminPool;

  /** Pool do administrador do banco. */
  public javax.sql.DataSource adminDataSource() {
    if (adminPool != null) {
      return adminPool;
    }
    HikariDataSource pool = new HikariDataSource();
    pool.setJdbcUrl(db.database.container().getJdbcUrl());
    pool.setUsername(db.database.container().getUsername());
    pool.setPassword(db.database.container().getPassword());
    pool.setMaximumPoolSize(1);
    pool.setMinimumIdle(0);
    pools.add(pool);
    adminPool = pool;
    return pool;
  }

  @Override
  public void close() {
    pools.forEach(HikariDataSource::close);
    timestamps.close();
    productionTsa.close();
    sandboxTsa.close();
    db.close();
  }
}
