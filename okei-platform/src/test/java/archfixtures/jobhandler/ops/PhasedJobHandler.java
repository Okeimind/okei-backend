package archfixtures.jobhandler.ops;

/** Imita o tratador de três fases. */
public interface PhasedJobHandler extends TypedJobHandler {

  void prepare();

  void call();

  void apply();
}
