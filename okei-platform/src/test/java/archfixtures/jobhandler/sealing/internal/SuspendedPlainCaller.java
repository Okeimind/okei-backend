package archfixtures.jobhandler.sealing.internal;

import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Subclasse que suspende: quem depende da classe concreta pode receber esta. */
public class SuspendedPlainCaller extends PlainCaller {

  @Override
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public void call() {}
}
