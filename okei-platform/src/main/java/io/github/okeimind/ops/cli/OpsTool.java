package io.github.okeimind.ops.cli;

import io.github.okeimind.ops.cli.CommandLine.Invocation;
import io.github.okeimind.ops.cli.CommandLine.UsageException;
import io.github.okeimind.ops.cli.OpsProfileGuard.OpsProfileRefusedException;
import java.io.PrintStream;
import java.util.function.Consumer;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Ponto de entrada da ferramenta de operação, o perfil {@code ops}. Lê os argumentos, recusa o que
 * é inválido antes de subir, sobe o contexto sem servidor web e roda um comando. Os argumentos
 * nunca chegam ao Spring como propriedades: banco, senha e {@code okei.environment} vêm do ambiente
 * do processo.
 *
 * <p>Saída padrão: só o resultado do comando, depois do {@code COMMIT}. Saída de erro: o motivo
 * categorizado da recusa, e o log da aplicação em JSON. Código de saída zero só no sucesso.
 */
public final class OpsTool {

  private OpsTool() {}

  public static void main(String[] args) {
    System.exit(execute(args, System.out, System.err, builder -> {}));
  }

  /**
   * Roda a ferramenta com as saídas dadas. O ajuste do construtor da aplicação serve aos testes,
   * que passam o banco e os perfis de teste.
   */
  static int execute(
      String[] args,
      PrintStream out,
      PrintStream err,
      Consumer<SpringApplicationBuilder> customization) {
    Invocation invocation;
    try {
      invocation = CommandLine.parse(args);
    } catch (UsageException refused) {
      err.println("erro: " + refused.getMessage());
      CommandLine.USAGE.forEach(err::println);
      err.flush();
      return ExitCode.USAGE;
    }
    ConfigurableApplicationContext context;
    try {
      context = start(customization);
    } catch (RuntimeException failure) {
      OpsProfileRefusedException refused = refusal(failure);
      err.println(
          "erro: startup_failed" + (refused == null ? "" : " (" + refused.getMessage() + ")"));
      err.flush();
      return ExitCode.STARTUP_FAILED;
    }
    try (context) {
      return context.getBean(OpsCommands.class).execute(invocation, out, err);
    }
  }

  /** Sobe o contexto do perfil {@code ops}, sem argumentos de linha de comando. */
  static ConfigurableApplicationContext start(Consumer<SpringApplicationBuilder> customization) {
    SpringApplicationBuilder builder =
        new SpringApplicationBuilder(OpsToolApplication.class)
            .profiles("ops")
            .web(WebApplicationType.NONE)
            .bannerMode(Banner.Mode.OFF)
            .logStartupInfo(false)
            .registerShutdownHook(false)
            .addCommandLineProperties(false);
    customization.accept(builder);
    return builder.run();
  }

  private static OpsProfileRefusedException refusal(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof OpsProfileRefusedException refused) {
        return refused;
      }
    }
    return null;
  }
}
