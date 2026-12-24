package io.github.okeimind.sealing.signer;

/** Entrada do processo. Sai com código 1 quando a subida é recusada. */
public final class SealSignerMain {

  private SealSignerMain() {}

  public static void main(String[] args) {
    try {
      SealSigner signer = SealSigner.start(SignerProperties.system());
      Runtime.getRuntime().addShutdownHook(new Thread(signer::close, "seal-signer-shutdown"));
    } catch (StartupRefusedException e) {
      System.err.println(e.getMessage());
      System.exit(1);
    } catch (RuntimeException e) {
      // A exceção pode citar caminho ou valor, e não vai à saída.
      System.err.println("Refusing to start: unexpected failure");
      System.exit(1);
    }
  }
}
