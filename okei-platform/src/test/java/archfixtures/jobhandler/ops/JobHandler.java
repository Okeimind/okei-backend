package archfixtures.jobhandler.ops;

/** Imita o tratador de uma transação. */
public interface JobHandler extends TypedJobHandler {

  void handle();
}
