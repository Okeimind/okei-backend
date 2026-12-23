package archfixtures.opstool.ops.cli;

import archfixtures.opstool.envelopes.Archive;

/** Isca por interface injetada: a implementação grava, e a ferramenta não passa pela identidade. */
public class InjectedAppend {

  private final Archive archive;

  public InjectedAppend(Archive archive) {
    this.archive = archive;
  }

  public void run(String envelope) {
    archive.archive(envelope);
  }
}
