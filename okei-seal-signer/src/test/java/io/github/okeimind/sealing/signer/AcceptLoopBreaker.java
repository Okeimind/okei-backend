package io.github.okeimind.sealing.signer;

import java.lang.reflect.Field;
import java.net.ServerSocket;

/** O processo de verdade, com o laço de aceitação morto por reflexão logo depois da subida. */
final class AcceptLoopBreaker {

  private AcceptLoopBreaker() {}

  public static void main(String[] args) throws Exception {
    SealSigner signer = SealSignerMain.run(SignerProperties.system());
    Object server = read(signer, "server");
    ((ServerSocket) read(server, "listener")).close();
  }

  private static Object read(Object owner, String name) throws ReflectiveOperationException {
    Field field = owner.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(owner);
  }
}
