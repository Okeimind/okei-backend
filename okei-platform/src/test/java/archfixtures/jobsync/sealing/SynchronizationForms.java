package archfixtures.jobsync.sealing;

import archfixtures.jobsync.ops.PhasedJobHandler;
import archfixtures.jobsync.ops.TypedJobHandler;
import archfixtures.jobsync.sealing.internal.RecordingSteps;
import archfixtures.jobsync.tenancy.internal.ListedGateway;
import archfixtures.jobsync.tenancy.internal.OpenedScopesReport;
import archfixtures.jobsyncsupport.LibraryRegistrar;
import archfixtures.jobsyncsupport.LibrarySynchronization;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Iscas: cada tratador de três fases registra uma sincronização por uma forma, e só por ela. */
public final class SynchronizationForms {

  private SynchronizationForms() {}

  public static class InPrepare implements PhasedJobHandler {
    @Override
    public void prepare() {
      TransactionSynchronizationManager.registerSynchronization(null);
    }
  }

  public static class InCall implements PhasedJobHandler {
    @Override
    public void call() {
      TransactionSynchronizationManager.registerSynchronization(null);
    }
  }

  public static class InApply implements PhasedJobHandler {
    @Override
    public void apply() {
      TransactionSynchronizationManager.registerSynchronization(null);
    }
  }

  public static class InALambda implements PhasedJobHandler {
    @Override
    public void apply() {
      Runnable later = () -> TransactionSynchronizationManager.registerSynchronization(null);
      later.run();
    }
  }

  public static class ByReference implements PhasedJobHandler {
    @Override
    public void apply() {
      Consumer<TransactionSynchronization> register =
          TransactionSynchronizationManager::registerSynchronization;
      register.accept(null);
    }
  }

  /** Em dois saltos: o tratador chama um serviço, e o serviço chama quem registra. */
  public static class TwoHops implements PhasedJobHandler {
    private final RecordingSteps steps;

    public TwoHops(RecordingSteps steps) {
      this.steps = steps;
    }

    @Override
    public void apply() {
      steps.run();
    }
  }

  public static class Injected implements PhasedJobHandler {
    private final Recorder recorder;

    public Injected(Recorder recorder) {
      this.recorder = recorder;
    }

    @Override
    public void apply() {
      recorder.record();
    }
  }

  /** Implementa a sincronização e a entrega a quem a registra, fora do alcance da busca. */
  public static class HandsOver implements PhasedJobHandler, TransactionSynchronization {
    @Override
    public void apply() {
      LibraryRegistrar.accept(this);
    }
  }

  /** Cria a sincronização de uma biblioteca e a entrega. */
  public static class Instantiates implements PhasedJobHandler {
    @Override
    public void apply() {
      LibraryRegistrar.accept(new LibrarySynchronization());
    }
  }

  public static class InstantiatesByReference implements PhasedJobHandler {
    @Override
    public void apply() {
      Supplier<TransactionSynchronization> created = LibrarySynchronization::new;
      LibraryRegistrar.accept(created.get());
    }
  }

  /** Alcança uma classe que só tem o começo do nome de uma entrada da lista. */
  public static class NamedLikeAnEntry implements PhasedJobHandler {
    private final OpenedScopesReport report;

    public NamedLikeAnEntry(OpenedScopesReport report) {
      this.report = report;
    }

    @Override
    public void apply() {
      report.write();
    }
  }

  /** Alcança quem registra através de uma classe que o teste põe na lista. */
  public static class BehindAnEntry implements PhasedJobHandler {
    private final ListedGateway gateway;

    public BehindAnEntry(ListedGateway gateway) {
      this.gateway = gateway;
    }

    @Override
    public void apply() {
      gateway.open();
    }
  }

  /** Fora da regra: o tratador de uma transação só não tem valor de fase em memória. */
  public static class SinglePhase implements TypedJobHandler {
    @Override
    public String type() {
      return "bait.single";
    }

    public void handle() {
      TransactionSynchronizationManager.registerSynchronization(null);
    }
  }
}
