package archfixtures.txlisteners;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** Iscas: o Spring chama o método numa fase da transação de quem publicou o evento. */
public final class TransactionListeners {

  private TransactionListeners() {}

  public static class Direct {
    @TransactionalEventListener
    public void on(String event) {}
  }

  public static class InAnotherPhase {
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    void on(String event) {}
  }

  @Retention(RetentionPolicy.RUNTIME)
  @TransactionalEventListener
  public @interface AfterTheTransaction {}

  public static class Composed {
    @AfterTheTransaction
    public void on(String event) {}
  }

  /** Controle que passa: roda na chamada de quem publicou, sem fase de transação. */
  public static class Plain {
    @EventListener
    public void on(String event) {}
  }
}
