package archfixtures.outbound.storage;

import software.amazon.awssdk.services.s3.S3Client;

/** Controle: classe da lista de exceções, passada por literal no teste. */
public final class ListedClient {

  public Object open() {
    return S3Client.builder().build();
  }

  /** Classe interna de uma exceção: também passa. */
  public static final class Nested {

    public Object open() {
      return S3Client.builder().build();
    }
  }
}
