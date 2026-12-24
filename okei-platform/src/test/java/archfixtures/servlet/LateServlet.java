package archfixtures.servlet;

import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.support.HttpRequestHandlerServlet;

/** Isca: servlet de biblioteca registrado pela API do Tomcat depois da conferência da subida. */
@Configuration(proxyBeanMethods = false)
public class LateServlet {

  @Bean
  ApplicationListener<WebServerInitializedEvent> late() {
    return event -> {
      Tomcat tomcat = ((TomcatWebServer) event.getWebServer()).getTomcat();
      Context context = (Context) tomcat.getHost().findChildren()[0];
      Tomcat.addServlet(context, "late", new HttpRequestHandlerServlet());
      context.addServletMappingDecoded("/v1/late/*", "late");
    };
  }
}
