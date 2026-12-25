package archfixtures.triggerguard.ops.internal.guard;

import archfixtures.triggerguard.ops.internal.jobs.JobQueries;

/** Isca: lê a fila por uma classe do mesmo módulo. */
public class QueueReadingGuard {

  public long verify() {
    return new JobQueries().pending();
  }
}
