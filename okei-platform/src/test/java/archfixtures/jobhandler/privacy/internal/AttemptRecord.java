package archfixtures.jobhandler.privacy.internal;

import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Grava na transação de quem chama. */
public class AttemptRecord {

  @Transactional(propagation = Propagation.MANDATORY)
  public void save() {}
}
