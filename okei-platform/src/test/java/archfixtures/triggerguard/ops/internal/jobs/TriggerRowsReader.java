package archfixtures.triggerguard.ops.internal.jobs;

import archfixtures.triggerguard.ops.internal.guard.MainTriggers.Trigger;

/** Não conforme: só recebe linhas da lista, num vetor do tipo aninhado. */
public class TriggerRowsReader {

  public int count(Trigger[] rows) {
    return rows.length;
  }
}
