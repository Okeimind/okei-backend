package archfixtures.verifiernet.shared;

/** Classe permitida de {@code shared}: só cálculo. */
public final class Hashing {

  private Hashing() {}

  public static int of(byte[] data) {
    return java.util.Arrays.hashCode(data);
  }
}
