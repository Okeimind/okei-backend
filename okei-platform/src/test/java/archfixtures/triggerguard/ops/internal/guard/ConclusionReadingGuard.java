package archfixtures.triggerguard.ops.internal.guard;

import archfixtures.triggerguard.shared.ControlRuns;

/** Isca: lê uma tabela da aplicação pelo repositório dela. */
public class ConclusionReadingGuard {

  public long verify() {
    return new ControlRuns().conclusions();
  }
}
