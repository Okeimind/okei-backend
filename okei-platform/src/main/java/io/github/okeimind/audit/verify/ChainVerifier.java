package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.AuditScope;
import java.sql.Connection;
import java.time.Clock;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Verificação só da cadeia de um escopo, sem checkpoints: recalcula cada evento, confere o {@code
 * seq} contíguo, o encadeamento e a cabeça, e aponta o primeiro registro inválido. É a que roda com
 * o contexto de uma conta, pela RLS, para um envelope: os papéis de runtime não leem as tabelas da
 * âncora, e o resultado não diz se um evento está ancorado.
 */
public final class ChainVerifier {

  private static final Logger LOG = LoggerFactory.getLogger(ChainVerifier.class);

  private final TrailSource source;
  private final VerifierOptions options;
  private final Clock clock;

  public ChainVerifier(TrailSource source, VerifierOptions options, Clock clock) {
    this.source = Objects.requireNonNull(source, "source");
    this.options = Objects.requireNonNull(options, "options");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Verificador sobre a conexão dada, que precisa estar numa transação somente leitura em {@code
   * REPEATABLE READ} ou {@code SERIALIZABLE}, com o autocommit desligado.
   *
   * @throws AuditVerificationException com {@code CONNECTION_NOT_READ_ONLY} ou {@code
   *     CONNECTION_WITHOUT_SNAPSHOT} quando não está
   */
  public static ChainVerifier over(Connection connection, VerifierOptions options, Clock clock) {
    return new ChainVerifier(JdbcTrailSource.readOnly(connection, options), options, clock);
  }

  public ChainResult verify(String environment, AuditScope scope) {
    AuditVerifier.requireEnvironment(environment);
    Objects.requireNonNull(scope, "scope");
    ChainResult result =
        new ScopeWalker(source, options, true)
            .walk(environment, scope, null, new Deadline(clock, options))
            .toChainResult();
    if (!result.passed()) {
      LOG.warn(
          "audit verify chain failed: environment={} scope_type={} seq={} reason={} complete={}",
          environment,
          scope.type().value(),
          result.firstInvalid().map(Finding::seq).orElse(0L),
          result.firstInvalid().map(Finding::reason).orElse(null),
          result.complete());
    }
    return result;
  }
}
