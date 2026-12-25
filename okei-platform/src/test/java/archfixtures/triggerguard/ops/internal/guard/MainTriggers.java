package archfixtures.triggerguard.ops.internal.guard;

import java.util.Set;

/** A lista fixa da conferência. */
public final class MainTriggers {

  /** Um gatilho da lista. */
  public record Trigger(String name) {}

  public static final Set<Trigger> TRIGGERS = Set.of(new Trigger("guard"));

  private MainTriggers() {}
}
