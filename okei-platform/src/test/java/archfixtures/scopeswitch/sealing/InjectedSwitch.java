package archfixtures.scopeswitch.sealing;

/** Isca por interface injetada: o serviço só conhece a interface. */
public class InjectedSwitch {

  private final ScopeHelper helper;

  public InjectedSwitch(ScopeHelper helper) {
    this.helper = helper;
  }

  public String run() {
    return helper.inBothEnvironments();
  }
}
