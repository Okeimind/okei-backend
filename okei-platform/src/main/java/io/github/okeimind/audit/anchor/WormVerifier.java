package io.github.okeimind.audit.anchor;

import io.github.okeimind.audit.verify.AuditVerifier;
import io.github.okeimind.audit.verify.CheckpointEvidence;
import io.github.okeimind.audit.verify.Reason;
import io.github.okeimind.audit.verify.ScopeSelection;
import io.github.okeimind.audit.verify.VerificationReport;
import io.github.okeimind.audit.verify.VerifierOptions;
import io.github.okeimind.shared.InvalidTimestampException;
import io.github.okeimind.shared.StoredTimestampCheck;
import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.WormPort;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Verificação completa de um ambiente: parte da listagem de {@code checkpoints/{ambiente}/} na WORM
 * e exige igualdade nos dois sentidos com o banco, depois roda as conferências do modo só com o
 * banco ({@link AuditVerifier}) com os achados da WORM e do carimbo juntos.
 *
 * <ul>
 *   <li>ids das chaves contíguos de 1 até a última ({@link Reason#WORM_KEY_MISSING});
 *   <li>toda chave tem linha no banco do mesmo ambiente ({@link
 *       Reason#CHECKPOINT_MISSING_IN_DATABASE}) igual à versão mais antiga dela ({@link
 *       Reason#CHECKPOINT_DIFFERS_FROM_WORM});
 *   <li>toda linha do banco do ambiente tem chave na WORM ({@link
 *       Reason#CHECKPOINT_MISSING_IN_WORM});
 *   <li>chave com mais de uma versão reprova ({@link Reason#WORM_EXTRA_VERSION});
 *   <li>toda versão em modo compliance, com retenção até pelo menos a gravação mais o prazo
 *       configurado ({@link Reason#WORM_NOT_COMPLIANT});
 *   <li>o carimbo guardado na linha conferido sem rede contra as âncoras do ambiente ({@link
 *       Reason#STAMP_UNTRUSTED_TSA}, {@link Reason#STAMP_INVALID_SIGNATURE}, {@link
 *       Reason#STAMP_INVALID_TSA_CERTIFICATE}).
 * </ul>
 *
 * <p>Não é bean do Spring e não abre conexão: lê o banco pela conexão de quem chama, que precisa
 * estar numa transação somente leitura com instantâneo, como a do {@link AuditVerifier}. O banco é
 * lido antes da WORM: um checkpoint gravado durante a verificação pode sair como {@code
 * CHECKPOINT_MISSING_IN_DATABASE} no último id, e a verificação se repete.
 */
public final class WormVerifier {

  private static final Logger LOG = LoggerFactory.getLogger(WormVerifier.class);

  private final Connection connection;
  private final AuditVerifier verifier;
  private final CheckpointWorm worm;
  private final StoredTimestampCheck stamps;
  private final WormCompliance compliance;
  private final Controls controls;

  /** Controles da verificação; os testes desligam um de cada vez para provar que cada um vale. */
  record Controls(
      boolean compareWithWorm,
      boolean databaseInWorm,
      boolean wormInDatabase,
      boolean oldestVersion,
      boolean refuseExtraVersion,
      boolean contiguousKeys,
      boolean checkStamp,
      boolean checkCompliance,
      boolean stampOfOwnEnvironment) {

    static final Controls ALL = new Controls(true, true, true, true, true, true, true, true, true);
  }

  private WormVerifier(
      Connection connection,
      AuditVerifier verifier,
      WormPort worm,
      StoredTimestampCheck stamps,
      WormCompliance compliance,
      Controls controls) {
    this.connection = connection;
    this.verifier = verifier;
    this.worm = new CheckpointWorm(worm);
    this.stamps = Objects.requireNonNull(stamps, "stamps");
    this.compliance = Objects.requireNonNull(compliance, "compliance");
    this.controls = controls;
  }

  /**
   * Verificador sobre a conexão dada, que precisa estar numa transação somente leitura em {@code
   * REPEATABLE READ} ou {@code SERIALIZABLE}, com o autocommit desligado.
   *
   * @param stamps conferência do carimbo guardado com as âncoras de cada ambiente
   * @param compliance regra do modo compliance da WORM
   * @throws io.github.okeimind.audit.verify.AuditVerificationException quando a conexão não está
   *     numa transação somente leitura com instantâneo
   */
  public static WormVerifier over(
      Connection connection,
      WormPort worm,
      StoredTimestampCheck stamps,
      WormCompliance compliance,
      VerifierOptions options,
      Clock clock) {
    return over(connection, worm, stamps, compliance, options, clock, Controls.ALL);
  }

  static WormVerifier over(
      Connection connection,
      WormPort worm,
      StoredTimestampCheck stamps,
      WormCompliance compliance,
      VerifierOptions options,
      Clock clock,
      Controls controls) {
    AuditVerifier verifier = AuditVerifier.over(connection, options, clock);
    return new WormVerifier(connection, verifier, worm, stamps, compliance, controls);
  }

  /** Verifica o ambiente ({@code production} ou {@code sandbox}) contra a WORM. */
  public VerificationReport verify(String environment, ScopeSelection selection) {
    CheckpointWorm.prefix(environment);
    CheckpointEvidence evidence = new CheckpointEvidence();
    try {
      List<Long> rows = JdbcAnchorStore.ids(connection, environment, 0);
      CheckpointWorm.Keys keys = worm.keys(environment);
      collect(environment, new TreeSet<>(rows), new TreeSet<>(keys.ids()), evidence);
    } catch (SQLException e) {
      throw new JdbcAnchorStore.AnchorStoreException(e.getSQLState());
    }
    VerificationReport report = verifier.verify(environment, selection, evidence);
    LOG.info(
        "anchor worm verify finished: environment={} passed={} failed_checkpoints={}",
        environment,
        report.passed(),
        report.totals().failedCheckpoints());
    return report;
  }

  private void collect(
      String environment, TreeSet<Long> rows, TreeSet<Long> keys, CheckpointEvidence evidence)
      throws SQLException {
    if (controls.contiguousKeys() && !keys.isEmpty()) {
      for (long id = 1; id < keys.last(); id++) {
        if (!keys.contains(id)) {
          evidence.add(id, Reason.WORM_KEY_MISSING);
        }
      }
    }
    Set<Long> ids = new TreeSet<>(rows);
    ids.addAll(keys);
    for (long id : ids) {
      Optional<StoredCheckpoint> row =
          rows.contains(id)
              ? JdbcAnchorStore.checkpoint(connection, environment, id)
              : Optional.empty();
      row.ifPresent(found -> checkStamp(environment, found, evidence));
      if (!controls.compareWithWorm()) {
        continue;
      }
      if (!keys.contains(id)) {
        if (controls.databaseInWorm()) {
          evidence.add(id, Reason.CHECKPOINT_MISSING_IN_WORM);
        }
        continue;
      }
      List<String> versions = worm.versions(environment, id);
      if (versions.size() > 1 && controls.refuseExtraVersion()) {
        evidence.add(id, Reason.WORM_EXTRA_VERSION);
      }
      if (row.isEmpty()) {
        if (controls.wormInDatabase()) {
          evidence.add(id, Reason.CHECKPOINT_MISSING_IN_DATABASE);
        }
        checkCompliance(environment, id, versions, null, null, evidence);
        continue;
      }
      String compared =
          versions.isEmpty()
              ? null
              : controls.oldestVersion() ? versions.getFirst() : versions.getLast();
      byte[] content = compared == null ? null : worm.read(environment, id, compared).orElse(null);
      boolean same =
          content != null
              && CheckpointObject.matches(
                  row.get(), CheckpointWorm.key(environment, id), compared, content);
      if (!same) {
        evidence.add(id, Reason.CHECKPOINT_DIFFERS_FROM_WORM);
      }
      checkCompliance(environment, id, versions, row.get(), content, evidence);
    }
  }

  /** Toda versão da chave em modo compliance, com retenção até a gravação mais o prazo. */
  private void checkCompliance(
      String environment,
      long id,
      List<String> versions,
      @Nullable StoredCheckpoint row,
      byte @Nullable [] oldest,
      CheckpointEvidence evidence) {
    if (!controls.checkCompliance()) {
      return;
    }
    Instant writtenAt = writtenAt(environment, id, versions, row, oldest);
    for (String version : versions) {
      if (!compliance.versionCompliant(worm.retention(environment, id, version), writtenAt)) {
        evidence.add(id, Reason.WORM_NOT_COMPLIANT);
        return;
      }
    }
  }

  /**
   * Instante da gravação: o {@code created_at} do objeto mais antigo, quando ele é um checkpoint
   * válido; senão o da linha; senão o começo da época, e só o modo é conferido de fato.
   */
  private Instant writtenAt(
      String environment,
      long id,
      List<String> versions,
      @Nullable StoredCheckpoint row,
      byte @Nullable [] oldest) {
    byte[] content = oldest;
    if (content == null && !versions.isEmpty()) {
      content = worm.read(environment, id, versions.getFirst()).orElse(null);
    }
    if (content != null && !versions.isEmpty()) {
      try {
        return CheckpointObject.decode(
                content, environment, id, CheckpointWorm.key(environment, id), versions.getFirst())
            .header()
            .createdAt();
      } catch (CheckpointObject.InvalidObjectException e) {
        // fica com a linha
      }
    }
    return row == null ? Instant.EPOCH : row.header().createdAt();
  }

  /** O carimbo guardado na linha, sem rede, contra as âncoras do ambiente. */
  private void checkStamp(String environment, StoredCheckpoint row, CheckpointEvidence evidence) {
    if (!controls.checkStamp()) {
      return;
    }
    byte[] digest;
    try {
      digest = Checkpointer.sha256(HexFormat.of().parseHex(row.checkpointHash()));
    } catch (IllegalArgumentException e) {
      // checkpoint_hash fora do formato: o modo só com o banco já reprova
      return;
    }
    Optional<InvalidTimestampException.Reason> failure =
        stamps.check(
            timestampEnvironment(
                controls.stampOfOwnEnvironment() ? environment : otherEnvironment(environment)),
            row.tsaToken(),
            digest);
    failure.map(WormVerifier::reasonOf).ifPresent(reason -> evidence.add(row.id(), reason));
  }

  private static Reason reasonOf(InvalidTimestampException.Reason failure) {
    return switch (failure) {
      case UNTRUSTED_TSA -> Reason.STAMP_UNTRUSTED_TSA;
      case INVALID_SIGNATURE -> Reason.STAMP_INVALID_SIGNATURE;
      case INVALID_TSA_CERTIFICATE -> Reason.STAMP_INVALID_TSA_CERTIFICATE;
      case MESSAGE_IMPRINT_MISMATCH -> Reason.STAMP_DIGEST_MISMATCH;
      case NO_TOKEN, NONCE_MISMATCH, SKEW_EXCEEDED, POLICY_MISMATCH -> Reason.STAMP_INVALID;
    };
  }

  private static String otherEnvironment(String environment) {
    return environment.equals(TimestampEnvironment.PRODUCTION.value())
        ? TimestampEnvironment.SANDBOX.value()
        : TimestampEnvironment.PRODUCTION.value();
  }

  static TimestampEnvironment timestampEnvironment(String environment) {
    return environment.equals(TimestampEnvironment.PRODUCTION.value())
        ? TimestampEnvironment.PRODUCTION
        : TimestampEnvironment.SANDBOX;
  }
}
