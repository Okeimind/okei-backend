package archfixtures.servlet;

import jakarta.servlet.ServletContext;
import org.apache.catalina.Context;
import org.apache.catalina.Valve;
import org.apache.catalina.core.StandardHost;

/** Controle: válvula no host do Tomcat e leitura dos registros não registram servlet. */
public class TomcatHost {

  void configure(Context context, Valve valve, ServletContext servlets) {
    ((StandardHost) context.getParent()).getPipeline().addValve(valve);
    servlets.getServletRegistrations();
  }
}
