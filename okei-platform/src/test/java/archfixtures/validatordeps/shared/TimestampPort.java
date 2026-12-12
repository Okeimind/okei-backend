package archfixtures.validatordeps.shared;

/** Imita a porta do carimbo do tempo, que o validator não pode alcançar. */
public interface TimestampPort {
  byte[] timestamp(byte[] digest);
}
