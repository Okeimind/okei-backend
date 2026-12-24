package io.github.okeimind.ops.cli;

import static io.github.okeimind.ops.cli.CommandLine.ENVIRONMENT;
import static io.github.okeimind.ops.cli.CommandLine.NAME;
import static io.github.okeimind.ops.cli.CommandLine.OPERATOR;
import static io.github.okeimind.ops.cli.CommandLine.ORGANIZATION;
import static io.github.okeimind.ops.cli.CommandLine.TARGET;

import io.github.okeimind.audit.AuditRejectedException;
import io.github.okeimind.iam.OrganizationCredentials.Issued;
import io.github.okeimind.iam.operator.OperatorRefusedException;
import io.github.okeimind.iam.operator.OperatorRegistryException;
import io.github.okeimind.iam.operator.Operators;
import io.github.okeimind.ops.cli.CommandLine.Invocation;
import io.github.okeimind.ops.cli.OrganizationOperations.OrganizationRefusedException;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.Organizations.Status;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantContextException;
import io.github.okeimind.tenancy.TenantScope;
import java.io.PrintStream;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

/**
 * Os seis comandos da ferramenta. Cada comando roda numa transação: o que ele grava, inclusive os
 * eventos de trilha, fica junto ou não fica. A saída padrão só é escrita depois do {@code COMMIT},
 * e a chave aparece uma vez, nela.
 *
 * <p>Na falha, a saída de erro traz só o motivo categorizado e, quando o banco recusou, o SQLSTATE.
 * A mensagem do driver nunca sai: a do PostgreSQL traz a linha recusada inteira.
 */
final class OpsCommands {

  /** Aviso que segue a chave, a única vez que ela aparece. */
  static final String KEY_NOTICE =
      "Aviso: a chave aparece só agora. O banco guarda apenas o hash do segredo, e a chave não"
          + " pode ser mostrada de novo.";

  private final TenantContext tenants;
  private final OrganizationOperations operations;
  private final Operators operators;
  private final UuidV7Generator ids;
  private final Clock clock;

  OpsCommands(
      TenantContext tenants,
      OrganizationOperations operations,
      Operators operators,
      UuidV7Generator ids,
      Clock clock) {
    this.tenants = Objects.requireNonNull(tenants, "tenants");
    this.operations = Objects.requireNonNull(operations, "operations");
    this.operators = Objects.requireNonNull(operators, "operators");
    this.ids = Objects.requireNonNull(ids, "ids");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Aviso da saída de erro quando a saída padrão falha depois de uma credencial gravada. A falha
   * pode ter vindo depois de a chave ser escrita (disco cheio no aviso, leitor que fechou o cano):
   * o aviso não afirma que ela se perdeu.
   */
  static final String LOST_KEY_NOTICE =
      "A credencial foi gravada e continua ativa. A saída padrão falhou, e a chave pode ter chegado"
          + " ao destino inteira, em parte ou não ter chegado: apague o que foi escrito nele. Para"
          + " tirar esta chave de uso, revogue a credencial pelo key_id; até existir a rota de"
          + " credenciais, só o administrador do banco revoga (revoked_at). Para ter uma chave nova,"
          + " emita outra com issue-organization-credential.";

  /**
   * Resultado de um comando: as linhas da saída padrão e o que a saída de erro diz se a saída
   * padrão falhar. As linhas de recuperação nunca trazem a chave.
   */
  record Outcome(List<String> lines, List<String> recovery) {

    static Outcome of(List<String> lines) {
      return new Outcome(lines, lines);
    }
  }

  /** Executa o comando e devolve o código de saída. */
  int execute(Invocation invocation, PrintStream out, PrintStream err) {
    Outcome outcome;
    try {
      outcome =
          switch (invocation.command()) {
            case CommandLine.REGISTER_OPERATOR -> registerOperator(invocation);
            case CommandLine.DEACTIVATE_OPERATOR -> deactivateOperator(invocation);
            case CommandLine.CREATE_ORGANIZATION -> createOrganization(invocation);
            case CommandLine.ISSUE_ORGANIZATION_CREDENTIAL -> issueCredential(invocation);
            case CommandLine.DEACTIVATE_ORGANIZATION ->
                changeStatus(invocation, Status.ACTIVE, Status.DEACTIVATED);
            case CommandLine.REACTIVATE_ORGANIZATION ->
                changeStatus(invocation, Status.DEACTIVATED, Status.ACTIVE);
            default -> throw new IllegalStateException("command checked by the parser");
          };
    } catch (RuntimeException failure) {
      return fail(failure, err);
    }
    // A transação já fez COMMIT: só agora a saída é escrita.
    outcome.lines().forEach(out::println);
    out.flush();
    if (out.checkError()) {
      // O PrintStream engole a falha de escrita: sem esta conferência, a ferramenta sairia com 0
      // e a chave de uma credencial já gravada se perderia sem aviso.
      err.println("erro: output_failed");
      outcome.recovery().forEach(err::println);
      err.flush();
      return ExitCode.OUTPUT_FAILED;
    }
    return ExitCode.OK;
  }

  // Operadores

  private Outcome registerOperator(Invocation invocation) {
    String name = invocation.required(NAME);
    UUID id =
        invocation.flag(CommandLine.BOOTSTRAP)
            ? operators.bootstrap(ids.next(), name)
            : operators.register(ids.next(), name, invocation.option(OPERATOR));
    return Outcome.of(List.of("Operador: " + id));
  }

  private Outcome deactivateOperator(Invocation invocation) {
    UUID target = invocation.uuid(TARGET);
    operators.deactivate(target, invocation.option(OPERATOR));
    return Outcome.of(List.of("Operador inativado: " + target));
  }

  // Organização

  private Outcome createOrganization(Invocation invocation) {
    String environment = invocation.required(ENVIRONMENT);
    UUID organization = ids.next();
    UUID credential = ids.next();
    Instant now = clock.instant();
    Issued issued =
        tenants.call(
            TenantScope.org(environment, organization),
            status ->
                operations.create(
                    organization,
                    invocation.required(NAME),
                    credential,
                    now,
                    invocation.option(OPERATOR)));
    return new Outcome(
        List.of(
            "Organização: " + organization,
            "Credencial: " + issued.id(),
            "Chave: " + issued.key().reveal(),
            KEY_NOTICE),
        List.of(
            "Organização: " + organization,
            "Credencial: " + issued.id(),
            "key_id: " + issued.keyId(),
            LOST_KEY_NOTICE));
  }

  private Outcome issueCredential(Invocation invocation) {
    UUID organization = invocation.uuid(ORGANIZATION);
    UUID credential = ids.next();
    Instant now = clock.instant();
    Issued issued =
        tenants.call(
            TenantScope.org(invocation.required(ENVIRONMENT), organization),
            status -> operations.issue(organization, credential, now, invocation.option(OPERATOR)));
    return new Outcome(
        List.of("Credencial: " + issued.id(), "Chave: " + issued.key().reveal(), KEY_NOTICE),
        List.of("Credencial: " + issued.id(), "key_id: " + issued.keyId(), LOST_KEY_NOTICE));
  }

  /** O estado muda no escopo {@code org} de produção; a troca de escopo cobre o sandbox. */
  private Outcome changeStatus(Invocation invocation, Status from, Status to) {
    UUID organization = invocation.uuid(ORGANIZATION);
    tenants.run(
        TenantScope.org("production", organization),
        status -> operations.changeStatus(organization, from, to, invocation.option(OPERATOR)));
    return Outcome.of(
        List.of(
            (to == Status.DEACTIVATED ? "Organização desativada: " : "Organização reativada: ")
                + organization));
  }

  // Falhas

  /**
   * Escreve só a categoria e o SQLSTATE. A exceção não vai ao log nem à saída: a do banco traz a
   * linha recusada, com nome e hash.
   */
  static int fail(RuntimeException failure, PrintStream err) {
    int code;
    String line;
    switch (failure) {
      case OperatorRefusedException refused -> {
        code = ExitCode.OPERATOR_REFUSED;
        line = "operator_refused";
      }
      case OperatorRegistryException refused -> {
        code = ExitCode.REFUSED;
        line = refused.reason().code();
      }
      case OrganizationRefusedException refused -> {
        code = ExitCode.REFUSED;
        line = refused.code();
      }
      case AuditRejectedException rejected -> {
        code = ExitCode.WRITE_FAILED;
        line = "audit_refused " + rejected.reason().name().toLowerCase(java.util.Locale.ROOT);
        line = withState(line, rejected.sqlState());
      }
      case TenantContextException rejected -> {
        code = ExitCode.WRITE_FAILED;
        line = "tenant_context " + rejected.reason().name().toLowerCase(java.util.Locale.ROOT);
      }
      case DataAccessException database -> {
        code = ExitCode.WRITE_FAILED;
        line = withState("database_failure", sqlState(database));
      }
      // Falha no próprio COMMIT, como um gatilho adiado que recusa a transação.
      case TransactionException transaction -> {
        code = ExitCode.WRITE_FAILED;
        line = withState("database_failure", sqlState(transaction));
      }
      default -> {
        code = ExitCode.UNEXPECTED;
        line = "unexpected_failure";
      }
    }
    err.println("erro: " + line);
    err.flush();
    return code;
  }

  private static String withState(String line, @Nullable String state) {
    return state == null ? line : line + " (SQLSTATE " + state + ")";
  }

  /** SQLSTATE da primeira {@link SQLException} na cadeia de causas, sem a mensagem. */
  static @Nullable String sqlState(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        String state = sql.getSQLState();
        return state.matches("[0-9A-Z]{5}") ? state : null;
      }
    }
    return null;
  }
}
