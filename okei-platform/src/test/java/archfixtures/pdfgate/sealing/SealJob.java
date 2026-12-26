package archfixtures.pdfgate.sealing;

import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;

/** Cumpre a regra: o tratador do selo roda no papel que tem a porta. */
public class SealJob implements JobHandler {
  private final SealedPages pages;

  SealJob(SealedPages pages) {
    this.pages = pages;
  }

  @Override
  public String type() {
    return "bait";
  }

  @Override
  public void handle(Job job) throws Exception {
    pages.run();
  }
}
