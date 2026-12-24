package archfixtures.opstool.audit;

import java.util.function.Supplier;

public final class ActorContext {

  private ActorContext() {}

  public static <T> T call(AuditActor actor, Supplier<T> work) {
    return work.get();
  }

  public static void run(AuditActor actor, Runnable work) {
    work.run();
  }
}
