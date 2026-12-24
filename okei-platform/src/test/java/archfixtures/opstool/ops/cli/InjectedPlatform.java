package archfixtures.opstool.ops.cli;

import archfixtures.opstool.privacy.Cleaner;

/** Isca por interface injetada: a implementação declara plataforma. */
public class InjectedPlatform {

  private final Cleaner cleaner;

  public InjectedPlatform(Cleaner cleaner) {
    this.cleaner = cleaner;
  }

  public void run(String envelope) {
    cleaner.clean(envelope);
  }
}
