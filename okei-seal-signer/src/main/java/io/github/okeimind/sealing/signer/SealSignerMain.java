package io.github.okeimind.sealing.signer;

/** Entrada do processo. Sai com código 1 quando a subida é recusada. */
public final class SealSignerMain {

  private static final String LOG_MANAGER = "java.util.logging.manager";

  private SealSignerMain() {}

  public static void main(String[] args) {
    chooseLogManager();
    try {
      SealSigner signer = SealSigner.start(SignerProperties.system());
      SignerLogManager.hold();
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    signer.close();
                    SignerLogManager.release();
                  },
                  "seal-signer-shutdown"));
    } catch (StartupRefusedException e) {
      System.err.println(e.getMessage());
      System.exit(1);
    } catch (RuntimeException e) {
      // A exceção pode citar caminho ou valor, e não vai à saída.
      System.err.println("Refusing to start: unexpected failure");
      System.exit(1);
    }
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
