package archfixtures.validatordeps.sealing;

public interface KmsPort {

  byte[] sign(byte[] digest);
}
