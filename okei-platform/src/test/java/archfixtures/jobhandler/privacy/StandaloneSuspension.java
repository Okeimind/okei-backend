package archfixtures.jobhandler.privacy;

import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Controle que passa: suspende a transação, e nenhum tratador de job a alcança. */
public class StandaloneSuspension {

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public void run() {}
}
