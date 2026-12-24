package archfixtures.jobsync.ops;

/** Imita o tratador de três fases. As fases vazias deixam cada isca escrever só a dela. */
public interface PhasedJobHandler extends TypedJobHandler {

  @Override
  default String type() {
    return "bait.sync";
  }

  default void prepare() {}

  default void call() {}

  default void apply() {}
}
