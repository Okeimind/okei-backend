package archfixtures.verifiernet.shared;

/** Imita a porta do carimbo do tempo, que o verificador não pode alcançar. */
public interface TimestampPort {
  byte[] timestamp(byte[] digest);
}
