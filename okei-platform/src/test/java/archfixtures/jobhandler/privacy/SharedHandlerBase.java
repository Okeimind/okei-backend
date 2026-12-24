package archfixtures.jobhandler.privacy;

import archfixtures.jobhandler.ops.JobHandler;

/** Base comum de dois tratadores: um que passa e um que suspende. */
public abstract class SharedHandlerBase implements JobHandler {

  @Override
  public String type() {
    return "shared.base";
  }

  /** Controle que passa: não responde pelo outro tratador da mesma base. */
  public static class Compliant extends SharedHandlerBase {
    @Override
    public void handle() {}
  }
}
