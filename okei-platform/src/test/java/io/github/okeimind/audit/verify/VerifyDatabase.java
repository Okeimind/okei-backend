package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.audit.internal.EventHash;
import io.github.okeimind.audit.internal.HashedEvent;
import io.github.okeimind.audit.verify.TrailSource.Event;
import io.github.okeimind.audit.verify.TrailSource.Leaf;
import io.github.okeimind.db.EnvelopeFixtures;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.TenantFixtures;
import io.github.okeimind.shared.Jcs;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Banco dos testes do verificador: as migrações reais, a aplicação com a configuração automática
 * real conectada como {@code app_api} (o {@code append} de verdade), o administrador do banco como
 * atacante, com os gatilhos da trilha desligados, e o montador de checkpoint dos testes gravando
 * como administrador.
 */
public final class VerifyDatabase implements AutoCloseable {

  public static final String PRODUCTION = "production";
  public static final String SANDBOX = "sandbox";
  public static final Instant START = Instant.parse("2026-12-19T10:00:00Z");

  /**
   * Aplicação com a configuração automática real, sem varredura de componentes, e o catálogo livre:
   * os testes do verificador gravam payloads fora do catálogo de eventos.
   */
  @EnableAutoConfiguration
  static class VerifyApplication {

    @org.springframework.context.annotation.Bean
    static org.springframework.beans.factory.config.BeanPostProcessor freePayloadTrail(
        org.springframework.beans.factory.ObjectProvider<
                io.github.okeimind.audit.internal.ChainWriter>
            writer) {
      return io.github.okeimind.audit.internal.FreePayloads.replacingTheTrail(writer);
    }
  }

  public final MigratedPostgres database;
  public final MutableClock clock = new MutableClock(START, ZoneOffset.UTC);
  public final TestStamps stamps = TestStamps.create();
  private final ConfigurableApplicationContext context;
  private final TenantContext tenants;
  private final AuditTrail trail;

  /** Diferença entre o relógio da TSA e o do job; positiva com a TSA adiantada. */
  public Duration tsaOffset = Duration.ZERO;

  public record Tenant(UUID organizationId, UUID accountId, String environment) {

    public TenantScope account() {
      return TenantScope.account(environment, organizationId, accountId);
    }

    public TenantScope org() {
      return TenantScope.org(environment, organizationId);
    }
  }

  private VerifyDatabase(PostgreSQLContainer postgres) throws SQLException {
    this.database = MigratedPostgres.migrate(postgres);
    this.context =
        new SpringApplicationBuilder(VerifyApplication.class)
            .web(WebApplicationType.NONE)
            .bannerMode(Banner.Mode.OFF)
            .initializers(initialized -> {
              initialized.getBeanFactory().registerSingleton("clock", clock);
              initialized
                  .getBeanFactory()
                  .registerSingleton("uuidV7Generator", new UuidV7Generator(clock));
            })
            .run(
                "--spring.autoconfigure.exclude=",
                "--spring.flyway.enabled=false",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=app_api",
                "--spring.datasource.password=" + database.passwordOf("app_api"),
                "--spring.datasource.hikari.maximum-pool-size=2",
                "--spring.datasource.hikari.minimum-idle=1");
    this.tenants = context.getBean(TenantContext.class);
    this.trail = context.getBean(AuditTrail.class);
  }

  public static VerifyDatabase start(PostgreSQLContainer postgres) throws SQLException {
    return new VerifyDatabase(postgres);
  }

  @Override
  public void close() {
    context.close();
  }

  // Tenants e escopos

  public UUID organization() throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = database.admin()) {
      TenantFixtures.createOrganization(admin, id, "Organization " + id, START);
    }
    return id;
  }

  public Tenant account(UUID organizationId, String environment) throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = database.admin()) {
      TenantFixtures.createAccount(admin, id, organizationId, environment, "Account " + id, START);
    }
    return new Tenant(organizationId, id, environment);
  }

  /** Envelope da conta com a cadeia criada, pronto para receber eventos. */
  public AuditScope envelope(Tenant tenant) throws SQLException {
    UUID id;
    try (Connection admin = database.admin()) {
      id =
          EnvelopeFixtures.envelopeRow(
              admin,
              new EnvelopeFixtures.Tenant(
                  tenant.organizationId(), tenant.accountId(), tenant.environment()),
              START);
    }
    AuditScope scope = AuditScope.envelope(id);
    tenants.run(tenant.account(), status -> trail.startChain(scope));
    return scope;
  }

  /** Acrescenta um evento pelo {@code append} real, numa transação própria do {@code app_api}. */
  public AppendedEvent append(Tenant tenant, AuditScope scope, Map<String, ?> data) {
    return append(tenant, AuditActor.operator(UUID.randomUUID()), scope, data);
  }

  /** O mesmo, com o ator dado. */
  public AppendedEvent append(
      Tenant tenant, AuditActor actor, AuditScope scope, Map<String, ?> data) {
    return tenants.call(
        tenant.account(),
        status -> ActorContext.call(actor, () -> trail.append(scope, "signer.viewed", data)));
  }

  public void appendMany(Tenant tenant, AuditScope scope, int count) {
    for (int i = 0; i < count; i++) {
      append(tenant, scope, Map.of("n", (long) i));
      clock.advance(Duration.ofMillis(1));
    }
  }

  // Verificação

  /** Trabalho com uma conexão. */
  @FunctionalInterface
  public interface SqlWork<T> {
    T run(Connection connection) throws SQLException;
  }

  /**
   * Roda o trabalho na conexão administrativa, numa transação somente leitura e com instantâneo.
   */
  public <T> T readOnly(SqlWork<T> work) throws SQLException {
    return readOnly(Connection.TRANSACTION_REPEATABLE_READ, work);
  }

  /** Roda o trabalho na conexão administrativa, somente leitura, no isolamento dado. */
  public <T> T readOnly(int isolation, SqlWork<T> work) throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      admin.setTransactionIsolation(isolation);
      admin.setReadOnly(true);
      try {
        return work.run(admin);
      } finally {
        admin.rollback();
      }
    }
  }

  public VerificationReport verify(String environment) throws SQLException {
    return verify(environment, VerifierOptions.defaults(), ScopeSelection.all());
  }

  public VerificationReport verify(
      String environment, VerifierOptions options, ScopeSelection selection) throws SQLException {
    return readOnly(connection ->
        AuditVerifier.over(connection, options, clock).verify(environment, selection));
  }

  /** O verificador sem a comparação entre a cabeça recalculada e a folha (controle negativo). */
  public VerificationReport verifyWithoutAnchoredHeads(String environment) throws SQLException {
    return readOnly(connection ->
        AuditVerifier.over(connection, VerifierOptions.defaults(), clock)
            .withoutAnchoredHeadComparison()
            .verify(environment, ScopeSelection.all()));
  }

  public ChainResult chain(String environment, AuditScope scope) throws SQLException {
    return readOnly(connection ->
        ChainVerifier.over(connection, VerifierOptions.defaults(), clock)
            .verify(environment, scope));
  }

  // Atacante: o administrador, com os gatilhos da trilha desligados

  public void attack(SqlWork<?> work) throws SQLException {
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      try (Statement statement = admin.createStatement()) {
        statement.execute("SET LOCAL session_replication_role = replica");
      }
      work.run(admin);
      admin.commit();
    }
  }

  public static int exec(Connection connection, String sql, @Nullable Object... parameters)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < parameters.length; i++) {
        if (parameters[i] == null) {
          statement.setNull(i + 1, Types.OTHER);
        } else {
          statement.setObject(i + 1, parameters[i]);
        }
      }
      return statement.executeUpdate();
    }
  }

  public List<Event> events(String environment, AuditScope scope) throws SQLException {
    return readOnly(connection ->
        JdbcTrailSource.readOnly(connection, VerifierOptions.defaults())
            .events(environment, scope, 0, VerifierOptions.MAX_PAGE_SIZE));
  }

  /**
   * Reescreve o escopo de forma consistente: os eventos dados, renumerados a partir de 1, com
   * {@code prev_hash} e hashes recalculados pelo mesmo cálculo do {@code append}, e a cabeça.
   */
  @SuppressWarnings("unchecked")
  public void rewrite(String environment, AuditScope scope, List<Event> edited)
      throws SQLException {
    attack(admin -> {
      exec(
          admin,
          "DELETE FROM public.audit_event WHERE environment = ? AND scope_type = ?"
              + " AND scope_id = ?",
          environment,
          scope.type().value(),
          scope.id());
      String previous = null;
      long seq = 1;
      for (Event event : edited) {
        String hash =
            EventHash.of(
                new HashedEvent(
                    event.organizationId(),
                    event.accountId(),
                    environment,
                    scope,
                    seq,
                    previous,
                    event.type(),
                    event.occurredAt(),
                    MemoryAnchor.actorType(event.actorType()),
                    event.actorId(),
                    event.onBehalfOf(),
                    (Map<String, @Nullable Object>) Jcs.parse(event.payload())));
        insertEvent(admin, environment, scope, event, seq, previous, hash);
        previous = hash;
        seq++;
      }
      exec(
          admin,
          "UPDATE public.audit_chain SET last_seq = ?, last_hash = ? WHERE environment = ?"
              + " AND scope_type = ? AND scope_id = ?",
          seq - 1,
          previous,
          environment,
          scope.type().value(),
          scope.id());
      return null;
    });
  }

  /** Grava a linha do evento como dada, com o {@code seq}, o anterior e o hash dados. */
  public static void insertEvent(
      Connection admin,
      String environment,
      AuditScope scope,
      Event event,
      long seq,
      @Nullable String prevHash,
      String hash)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.audit_event (environment, scope_type, scope_id, seq,"
                + " organization_id, account_id, prev_hash, hash, event_type, occurred_at,"
                + " actor_type, actor_id, on_behalf_of, payload)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)")) {
      statement.setString(1, environment);
      statement.setString(2, scope.type().value());
      statement.setObject(3, scope.id());
      statement.setLong(4, seq);
      statement.setObject(5, event.organizationId());
      statement.setObject(6, event.accountId(), Types.OTHER);
      statement.setString(7, prevHash);
      statement.setString(8, hash);
      statement.setString(9, event.type());
      statement.setTimestamp(10, Timestamp.from(event.occurredAt()));
      statement.setString(11, event.actorType());
      statement.setString(12, event.actorId());
      statement.setObject(13, event.onBehalfOf(), Types.OTHER);
      statement.setString(14, event.payload());
      statement.executeUpdate();
    }
  }

  // Checkpoints, montados pelo montador dos testes

  /** Cabeças do ambiente cujo {@code (escopo, last_seq)} ainda não é folha, como o job leria. */
  public List<AnchorLeaf> advancedHeads(String environment) throws SQLException {
    List<AnchorLeaf> heads = new ArrayList<>();
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT c.scope_type, c.scope_id, c.last_seq, c.last_hash FROM public.audit_chain c"
                    + " WHERE c.environment = ? AND c.last_seq > 0 AND NOT EXISTS (SELECT 1 FROM"
                    + " public.audit_checkpoint_leaf l WHERE l.environment = c.environment AND"
                    + " l.scope_type = c.scope_type AND l.scope_id = c.scope_id AND l.seq ="
                    + " c.last_seq)")) {
      statement.setString(1, environment);
      try (ResultSet row = statement.executeQuery()) {
        while (row.next()) {
          AuditScope.Type type =
              row.getString(1).equals("envelope")
                  ? AuditScope.Type.ENVELOPE
                  : row.getString(1).equals("account")
                      ? AuditScope.Type.ACCOUNT
                      : AuditScope.Type.ORGANIZATION;
          heads.add(
              new AnchorLeaf(
                  new AuditScope(type, row.getObject(2, UUID.class)),
                  row.getLong(3),
                  row.getString(4)));
        }
      }
    }
    return heads;
  }

  /**
   * Grava o próximo checkpoint do ambiente com as cabeças que avançaram, no instante do relógio.
   */
  public TrailSource.Checkpoint checkpoint(String environment) throws SQLException {
    return checkpoint(environment, advancedHeads(environment));
  }

  public TrailSource.Checkpoint checkpoint(String environment, List<AnchorLeaf> heads)
      throws SQLException {
    return checkpoint(environment, heads, stamps);
  }

  /** Como o anterior, com o carimbo da TSA dada. */
  public TrailSource.Checkpoint checkpoint(
      String environment, List<AnchorLeaf> heads, TestStamps with) throws SQLException {
    List<TrailSource.Checkpoint> existing = checkpoints(environment);
    long id = existing.isEmpty() ? 1 : existing.getLast().id() + 1;
    String prev = existing.isEmpty() ? null : existing.getLast().checkpointHash();
    CheckpointBuilder.Built built =
        CheckpointBuilder.build(
            with, environment, id, clock.instant(), clock.instant().plus(tsaOffset), prev, heads);
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      write(admin, environment, built);
      admin.commit();
    }
    return built.row();
  }

  /** Grava o checkpoint montado; com {@code replace}, apaga antes o de mesmo id e as folhas. */
  public static void write(Connection admin, String environment, CheckpointBuilder.Built built)
      throws SQLException {
    TrailSource.Checkpoint row = built.row();
    exec(
        admin,
        "INSERT INTO public.audit_checkpoint (environment, id, created_at, leaf_count,"
            + " merkle_root, prev_checkpoint_hash, checkpoint_hash, tsa_token, tsa_gen_time,"
            + " worm_key, worm_version_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        environment,
        row.id(),
        Timestamp.from(row.createdAt()),
        row.leafCount(),
        row.merkleRoot(),
        row.prevCheckpointHash(),
        row.checkpointHash(),
        row.tsaToken(),
        Timestamp.from(row.tsaGenTime()),
        "checkpoints/" + environment + "/" + String.format("%020d", row.id()),
        "v1");
    for (Leaf leaf : built.leaves()) {
      try (PreparedStatement statement =
          admin.prepareStatement(
              "INSERT INTO public.audit_checkpoint_leaf (environment, checkpoint_id, leaf_index,"
                  + " scope_type, scope_id, seq, head_hash, proof) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
        statement.setString(1, environment);
        statement.setLong(2, leaf.checkpointId());
        statement.setInt(3, leaf.index());
        statement.setString(4, leaf.scope().type().value());
        statement.setObject(5, leaf.scope().id());
        statement.setLong(6, leaf.seq());
        statement.setString(7, leaf.headHash());
        Array proof = admin.createArrayOf("text", leaf.proof().toArray());
        statement.setArray(8, proof);
        statement.executeUpdate();
      }
    }
  }

  /** Apaga o checkpoint e as folhas dele. */
  public static void deleteCheckpoint(Connection admin, String environment, long id)
      throws SQLException {
    exec(
        admin,
        "DELETE FROM public.audit_checkpoint_leaf WHERE environment = ? AND checkpoint_id = ?",
        environment,
        id);
    exec(
        admin,
        "DELETE FROM public.audit_checkpoint WHERE environment = ? AND id = ?",
        environment,
        id);
  }

  public List<TrailSource.Checkpoint> checkpoints(String environment) throws SQLException {
    return readOnly(connection ->
        JdbcTrailSource.readOnly(connection, VerifierOptions.defaults())
            .checkpoints(environment, 0, VerifierOptions.MAX_PAGE_SIZE));
  }

  /**
   * Refaz os checkpoints a partir de {@code fromId} para a cadeia como está gravada: as mesmas
   * folhas de escopo e {@code seq}, com a cabeça recalculada, a raiz, as provas, o encadeamento e
   * um carimbo novo. {@code createdAt} e {@code stampAt} dão o instante e o relógio da TSA de cada
   * um.
   */
  public void forgeCheckpoints(
      String environment,
      long fromId,
      java.util.function.LongFunction<Instant> createdAt,
      java.util.function.LongFunction<Instant> stampAt)
      throws SQLException {
    forgeCheckpoints(environment, fromId, createdAt, stampAt, stamps);
  }

  /** Como o anterior, com o carimbo da TSA dada. */
  public void forgeCheckpoints(
      String environment,
      long fromId,
      java.util.function.LongFunction<Instant> createdAt,
      java.util.function.LongFunction<Instant> stampAt,
      TestStamps with)
      throws SQLException {
    List<TrailSource.Checkpoint> rows = checkpoints(environment);
    List<List<Leaf>> leaves = new ArrayList<>();
    for (TrailSource.Checkpoint row : rows) {
      leaves.add(
          readOnly(connection ->
              JdbcTrailSource.readOnly(connection, VerifierOptions.defaults())
                  .checkpointLeaves(environment, row.id(), null, VerifierOptions.MAX_PAGE_SIZE)));
    }
    attack(admin -> {
      String prev = fromId == 1 ? null : rows.get((int) fromId - 2).checkpointHash();
      for (TrailSource.Checkpoint row : rows) {
        if (row.id() < fromId) {
          continue;
        }
        List<AnchorLeaf> heads = new ArrayList<>();
        for (Leaf leaf : leaves.get((int) row.id() - 1)) {
          heads.add(new AnchorLeaf(leaf.scope(), leaf.seq(), hashAt(admin, environment, leaf)));
        }
        CheckpointBuilder.Built built =
            CheckpointBuilder.build(
                with,
                environment,
                row.id(),
                createdAt.apply(row.id()),
                stampAt.apply(row.id()),
                prev,
                heads);
        deleteCheckpoint(admin, environment, row.id());
        write(admin, environment, built);
        prev = built.row().checkpointHash();
      }
      return null;
    });
  }

  private static String hashAt(Connection admin, String environment, Leaf leaf)
      throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement(
            "SELECT hash FROM public.audit_event WHERE environment = ? AND scope_type = ?"
                + " AND scope_id = ? AND seq = ?")) {
      statement.setString(1, environment);
      statement.setString(2, leaf.scope().type().value());
      statement.setObject(3, leaf.scope().id());
      statement.setLong(4, leaf.seq());
      try (ResultSet row = statement.executeQuery()) {
        return row.next() ? row.getString(1) : leaf.headHash();
      }
    }
  }
}
