package io.github.okeimind.sealing.signer;

import java.io.IOException;
import java.net.ServerSocket;

/** O processo de verdade, com o laço de aceitação morto por reflexão logo depois da subida. */
final class AcceptLoopBreaker {

  private AcceptLoopBreaker() {}

  public static void main(String[] args) {
    SealSignerMain.run(
        SignerProperties.system(),
        signer -> {
          try {
            ((ServerSocket) Reflection.read(Reflection.read(signer, "server"), "listener")).close();
          } catch (IOException e) {
            throw new IllegalStateException(e);
          }
        });
  }
}
