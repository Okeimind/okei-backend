package archfixtures.jobhandler.sealing;

import archfixtures.jobhandler.ops.JobHandler;
import archfixtures.jobhandler.sealing.internal.PlainCaller;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import org.springframework.core.annotation.AliasFor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Iscas: cada classe suspende a transação do job por uma forma diferente, e só por ela. */
public final class SuspensionForms {

  private SuspensionForms() {}

  /** Anotação composta com a propagação dada por quem usa. */
  @Transactional
  @Retention(RetentionPolicy.RUNTIME)
  public @interface JobTransaction {
    @AliasFor(annotation = Transactional.class, attribute = "propagation")
    Propagation mode() default Propagation.REQUIRED;
  }

  /** Anotação composta em que a propagação que suspende é o padrão do atributo. */
  @Transactional
  @Retention(RetentionPolicy.RUNTIME)
  public @interface OutsideByDefault {
    @AliasFor(annotation = Transactional.class, attribute = "propagation")
    Propagation mode() default Propagation.NOT_SUPPORTED;
  }

  /** Base das iscas: só o tipo do job. */
  private interface Bait extends JobHandler {
    @Override
    default String type() {
      return "bait.form";
    }
  }

  public static class AliasAtUse implements Bait {
    @Override
    @JobTransaction(mode = Propagation.NOT_SUPPORTED)
    public void handle() {}
  }

  public static class AliasDefault implements Bait {
    @Override
    @OutsideByDefault
    public void handle() {}
  }

  /** Interface que estende a do tratador e suspende no método padrão. */
  public interface SuspendedByInterface extends JobHandler {
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    default void handle() {}
  }

  public static class InterfaceDefaultMethod implements SuspendedByInterface {
    @Override
    public String type() {
      return "bait.form";
    }
  }

  /** A classe injetada é concreta e não suspende; a subclasse dela, sim. */
  public static class ConcreteInjected implements Bait {
    private final PlainCaller caller;

    public ConcreteInjected(PlainCaller caller) {
      this.caller = caller;
    }

    @Override
    public void handle() {
      caller.call();
    }
  }

  public static class OwnDefinition implements Bait {
    private final PlatformTransactionManager transactions;

    public OwnDefinition(PlatformTransactionManager transactions) {
      this.transactions = transactions;
    }

    @Override
    public void handle() {
      transactions.getTransaction(
          new TransactionDefinition() {
            @Override
            public int getPropagationBehavior() {
              return PROPAGATION_NOT_SUPPORTED;
            }
          });
    }
  }

  public static class NamedPropagation implements Bait {
    private final TransactionTemplate template;

    public NamedPropagation(TransactionTemplate template) {
      this.template = template;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void handle() {
      template.setPropagationBehaviorName("PROPAGATION_NOT_SUPPORTED");
    }
  }

  public static class ConstantInCode implements Bait {
    @Override
    public void handle() {
      run(Propagation.NOT_SUPPORTED);
    }

    private static void run(Propagation propagation) {}
  }

  public static class SetterReference implements Bait {
    private final TransactionTemplate template;

    public SetterReference(TransactionTemplate template) {
      this.template = template;
    }

    @Override
    public void handle() {
      IntConsumer propagation = template::setPropagationBehavior;
      propagation.accept(4);
    }
  }

  public static class ConstructorReference implements Bait {
    @Override
    public void handle() {
      IntFunction<TransactionDefinition> definition = DefaultTransactionDefinition::new;
      definition.apply(4);
    }
  }
}
