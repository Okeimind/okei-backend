package archfixtures.scopeswitch.envelopes;

import archfixtures.scopeswitch.envelopes.internal.SwitchHelper;

/** Isca em dois saltos: o serviço não chama a troca, mas a alcança pelo ajudante. */
public class TwoHopSwitch {

  private final SwitchHelper helper;

  public TwoHopSwitch(SwitchHelper helper) {
    this.helper = helper;
  }

  public String run() {
    return helper.other();
  }
}
