package archfixtures.pdfgate.webhooks;

import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;

/** Cumpre a regra: não chega a PDF nenhum. */
public class PlainJob implements JobHandler {
  private final Runnable task;

  PlainJob(Runnable task) {
    this.task = task;
  }

  @Override
  public String type() {
    return "bait";
  }

  @Override
  public void handle(Job job) throws Exception {
    task.run();
  }
}
