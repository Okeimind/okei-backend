package io.github.okeimind.ops.cli;

import io.github.okeimind.iam.operator.Operators;
import io.github.okeimind.tenancy.Organizations;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Leitura dos argumentos: o comando e as opções {@code --nome valor} e {@code --flag}. Os valores
 * são conferidos aqui, antes de a ferramenta subir: ambiente, nome e identificadores de alvo. O
 * {@code --operator} só é lido: quem o confere é a identidade de operador, na transação. A mensagem
 * de recusa nomeia a opção, nunca o valor.
 */
final class CommandLine {

  static final String REGISTER_OPERATOR = "register-operator";
  static final String DEACTIVATE_OPERATOR = "deactivate-operator";
  static final String CREATE_ORGANIZATION = "create-organization";
  static final String ISSUE_ORGANIZATION_CREDENTIAL = "issue-organization-credential";
  static final String DEACTIVATE_ORGANIZATION = "deactivate-organization";
  static final String REACTIVATE_ORGANIZATION = "reactivate-organization";

  static final String OPERATOR = "operator";
  static final String NAME = "name";
  static final String ENVIRONMENT = "environment";
  static final String ORGANIZATION = "organization";
  static final String TARGET = "target";
  static final String BOOTSTRAP = "bootstrap";

  private static final Set<String> ENVIRONMENTS = Set.of("production", "sandbox");

  /** Opções com valor, opções obrigatórias e marcações de cada comando. */
  private record Spec(Set<String> options, Set<String> required, Set<String> flags) {}

  private static final Map<String, Spec> COMMANDS =
      Map.of(
          REGISTER_OPERATOR, new Spec(Set.of(NAME, OPERATOR), Set.of(NAME), Set.of(BOOTSTRAP)),
          DEACTIVATE_OPERATOR, new Spec(Set.of(TARGET, OPERATOR), Set.of(TARGET), Set.of()),
          CREATE_ORGANIZATION,
              new Spec(Set.of(ENVIRONMENT, NAME, OPERATOR), Set.of(ENVIRONMENT, NAME), Set.of()),
          ISSUE_ORGANIZATION_CREDENTIAL,
              new Spec(
                  Set.of(ORGANIZATION, ENVIRONMENT, OPERATOR),
                  Set.of(ORGANIZATION, ENVIRONMENT),
                  Set.of()),
          DEACTIVATE_ORGANIZATION,
              new Spec(Set.of(ORGANIZATION, OPERATOR), Set.of(ORGANIZATION), Set.of()),
          REACTIVATE_ORGANIZATION,
              new Spec(Set.of(ORGANIZATION, OPERATOR), Set.of(ORGANIZATION), Set.of()));

  /** Comandos na ordem do texto de uso. */
  static final List<String> USAGE =
      List.of(
          "uso: <comando> [opções]",
          "  register-operator --name <nome> --operator <id>",
          "  register-operator --bootstrap --name <nome>",
          "  deactivate-operator --target <id> --operator <id>",
          "  create-organization --environment <production|sandbox> --name <nome> --operator <id>",
          "  issue-organization-credential --organization <id> --environment <production|sandbox>"
              + " --operator <id>",
          "  deactivate-organization --organization <id> --operator <id>",
          "  reactivate-organization --organization <id> --operator <id>");

  /** Recusa dos argumentos, com um código curto e, quando há, a opção. */
  static final class UsageException extends Exception {

    private static final long serialVersionUID = 1L;

    UsageException(String code, @Nullable String option) {
      super(option == null ? code : code + " --" + option, null, false, false);
    }
  }

  /** Comando lido, com as opções e as marcações. */
  record Invocation(String command, Map<String, String> options, Set<String> flags) {

    Invocation {
      options = Map.copyOf(options);
      flags = Set.copyOf(flags);
    }

    @Nullable String option(String name) {
      return options.get(name);
    }

    String required(String name) {
      String value = options.get(name);
      if (value == null) {
        throw new IllegalStateException("required option checked by the parser: " + name);
      }
      return value;
    }

    UUID uuid(String name) {
      return CommandLine.uuid(required(name)).orElseThrow();
    }

    boolean flag(String name) {
      return flags.contains(name);
    }

    @Override
    public String toString() {
      return "Invocation[" + command + ", options=" + options.keySet() + ", flags=" + flags + "]";
    }
  }

  private CommandLine() {}

  static Invocation parse(String[] args) throws UsageException {
    if (args == null || args.length == 0) {
      throw new UsageException("missing_command", null);
    }
    String command = args[0];
    Spec spec = COMMANDS.get(command);
    if (spec == null) {
      throw new UsageException("unknown_command", null);
    }
    Map<String, String> options = new LinkedHashMap<>();
    Set<String> flags = new LinkedHashSet<>();
    for (int i = 1; i < args.length; i++) {
      String arg = args[i];
      if (arg == null || !arg.startsWith("--") || arg.length() == 2) {
        throw new UsageException("unexpected_argument", null);
      }
      String name = arg.substring(2);
      if (spec.flags().contains(name)) {
        if (!flags.add(name)) {
          throw new UsageException("repeated_option", name);
        }
      } else if (spec.options().contains(name)) {
        if (i + 1 >= args.length) {
          throw new UsageException("missing_value", name);
        }
        if (options.putIfAbsent(name, args[++i]) != null) {
          throw new UsageException("repeated_option", name);
        }
      } else {
        throw new UsageException("unknown_option", null);
      }
    }
    for (String name : spec.required()) {
      if (!options.containsKey(name)) {
        throw new UsageException("missing_option", name);
      }
    }
    if (flags.contains(BOOTSTRAP) && options.containsKey(OPERATOR)) {
      throw new UsageException("bootstrap_without_operator", OPERATOR);
    }
    check(command, options);
    return new Invocation(command, options, flags);
  }

  private static void check(String command, Map<String, String> options) throws UsageException {
    String environment = options.get(ENVIRONMENT);
    if (environment != null && !ENVIRONMENTS.contains(environment)) {
      throw new UsageException("invalid_value", ENVIRONMENT);
    }
    String name = options.get(NAME);
    if (name != null) {
      boolean valid =
          command.equals(REGISTER_OPERATOR)
              ? Operators.validName(name)
              : Organizations.validName(name);
      if (!valid) {
        throw new UsageException("invalid_value", NAME);
      }
    }
    for (String id : List.of(ORGANIZATION, TARGET)) {
      String value = options.get(id);
      if (value != null && uuid(value).isEmpty()) {
        throw new UsageException("invalid_value", id);
      }
    }
  }

  /** UUID na forma canônica de 36 caracteres. */
  static Optional<UUID> uuid(String value) {
    if (value.length() != 36) {
      return Optional.empty();
    }
    try {
      UUID parsed = UUID.fromString(value);
      return parsed.toString().equalsIgnoreCase(value) ? Optional.of(parsed) : Optional.empty();
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }
}
