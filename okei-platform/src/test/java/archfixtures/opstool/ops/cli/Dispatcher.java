package archfixtures.opstool.ops.cli;

/** Cumpre a regra: chega ao append só por um método que passa pela identidade. */
public class Dispatcher {

  private final IdentifiedCancel cancel;

  public Dispatcher(IdentifiedCancel cancel) {
    this.cancel = cancel;
  }

  public void dispatch(String operator, String envelope) {
    cancel.run(operator, envelope);
  }
}
