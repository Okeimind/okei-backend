package archfixtures.jobhandler.sealing.internal;

import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Segundo salto: a anotação na classe suspende a transação de quem chama. */
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public class SuspendedCaller {

  public void call() {}
}
