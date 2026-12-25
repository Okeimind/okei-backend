package io.github.okeimind.sealing.signer;

/** O processo de verdade, em que a assinatura falha como quando a JVM não carregou uma classe. */
final class LostClassBreaker {

  /** Escrito quando a assinatura já está quebrada. */
  static final String READY = "signing_broken";

  private LostClassBreaker() {}

  public static void main(String[] args) {
    SealSignerMain.run(
        SignerProperties.system(),
        signer -> {
          Object handler = Reflection.read(Reflection.read(signer, "server"), "handler");
          DigestSigning broken =
              (algorithm, digest) -> {
                throw new NoClassDefFoundError("Could not initialize class nome-que-nao-aparece");
              };
          Reflection.write(handler, "signer", broken);
          System.out.println(READY);
        });
  }
}
