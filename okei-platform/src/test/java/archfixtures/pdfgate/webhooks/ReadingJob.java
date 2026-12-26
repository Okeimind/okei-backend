package archfixtures.pdfgate.webhooks;

import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;

/** Isca: o tratador chega ao PDFBox por outra classe. */
public class ReadingJob implements JobHandler {
  private final PageCounter counter;

  ReadingJob(PageCounter counter) {
    this.counter = counter;
  }

  @Override
  public String type() {
    return "bait";
  }

  @Override
  public void handle(Job job) throws Exception {
    counter.run();
  }
}
