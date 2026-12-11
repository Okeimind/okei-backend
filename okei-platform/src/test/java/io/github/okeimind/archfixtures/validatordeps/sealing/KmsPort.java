package io.github.okeimind.archfixtures.validatordeps.sealing;

public interface KmsPort {

  byte[] sign(byte[] digest);
}
