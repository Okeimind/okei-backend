package archfixtures.triggerguard.ops.internal.jobs;

import archfixtures.triggerguard.ops.internal.guard.MainTriggers;

/** Não conforme: lê a lista fixa da conferência fora do pacote dela. */
public class TriggerListReader {

  public int size() {
    return MainTriggers.TRIGGERS.size();
  }
}
