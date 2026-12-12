package archfixtures.validatordeps.shared.adapters.worm;

/** Imita o adaptador local da WORM, sem implementar a porta. */
public class DirectoryWorm {

  public byte[] read(String key) {
    return new byte[0];
  }
}
