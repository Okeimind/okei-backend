package archfixtures.outbound.storage;

import software.amazon.awssdk.services.s3.S3Client;

/** Isca: o nome começa pelo de uma exceção, e a classe não é ela. */
public final class ListedClientCopy {

  public Object open() {
    return S3Client.builder().build();
  }
}
