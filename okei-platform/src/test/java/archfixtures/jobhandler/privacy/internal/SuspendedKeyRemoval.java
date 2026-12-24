package archfixtures.jobhandler.privacy.internal;

import archfixtures.jobhandler.privacy.KeyRemoval;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Implementação que suspende a transação de quem chama. */
public class SuspendedKeyRemoval implements KeyRemoval {

  @Override
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public void remove() {}
}
