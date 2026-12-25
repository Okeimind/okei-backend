package archfixtures.servlet;

import org.apache.catalina.Container;
import org.apache.catalina.core.StandardWrapper;

/** Isca: servlet posto direto no contexto do Tomcat, só pelo nome da classe. */
public class WrapperChild {

  void add(Container context) {
    StandardWrapper wrapper = new StandardWrapper();
    wrapper.setServletClass("org.springframework.web.context.support.HttpRequestHandlerServlet");
    wrapper.addMapping("/v1/late/*");
    context.addChild(wrapper);
  }
}
