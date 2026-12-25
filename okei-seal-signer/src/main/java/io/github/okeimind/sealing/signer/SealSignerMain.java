package io.github.okeimind.sealing.signer;

import java.util.function.Consumer;

/**
 * Entrada do processo. Sai com código 1 quando a subida é recusada ou quando ele não tem mais como
 * atender sem que alguém o tenha parado, para que quem o supervisiona o suba de novo.
 */
public final class SealSignerMain {

  private static final String LOG_MANAGER = "java.util.logging.manager";

  private SealSignerMain() {}

  public static void main(String[] args) {
    run(SignerProperties.system(), signer -> {});
  }

  /**
   * Não volta. A thread principal fica à espera de uma falha, porque nessa hora o sistema pode não
   * dar outra.
   *
   * @param started recebe a instância já no ar
   */
  static void run(SignerProperties properties, Consumer<SealSigner> started) {
    chooseLogManager();
    try {
      SealSigner signer = SealSigner.start(properties);
      SignerLogManager.hold();
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    signer.close();
                    SignerLogManager.release();
                  },
                  "seal-signer-shutdown"));
      started.accept(signer);
      signer.awaitFailure();
    } catch (StartupRefusedException e) {
      System.err.println(e.getMessage());
    } catch (RuntimeException | Error e) {
      // A exceção pode citar caminho ou valor, e não vai à saída.
      System.err.println("Refusing to start: unexpected failure");
    }
    System.exit(1);
  }

  /**
   * Vale só antes de o {@code LogManager} do JDK ser inicializado, e um método estático da
   * subclasse já o inicializaria. Por isso fica aqui. Quem implanta pode escolher outro pela
   * propriedade.
   */
  private static void chooseLogManager() {
    if (System.getProperty(LOG_MANAGER) == null) {
      System.setProperty(LOG_MANAGER, SignerLogManager.class.getName());
    }
  }
}
