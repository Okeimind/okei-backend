package archfixtures.validatordeps.audit.anchor;

/** Classe do job da âncora, sem outra dependência proibida: só a regra do pacote a recusa. */
public class CheckpointRunner {
  public long lastId() {
    return 0;
  }
}
