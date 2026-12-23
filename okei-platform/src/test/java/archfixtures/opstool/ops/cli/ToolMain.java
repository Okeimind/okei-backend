package archfixtures.opstool.ops.cli;

/** O main da ferramenta, na lista fixa. */
public final class ToolMain {

  private ToolMain() {}

  public static void main(String[] args) {
    new Dispatcher(null).dispatch(args[0], args[1]);
  }
}
