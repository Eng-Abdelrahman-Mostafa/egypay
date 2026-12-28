package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.Egypay;
import java.util.Map;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;

/**
 * egypay's routes in a Spring MVC application, under {@code /{prefix}/} (EGYPAY_PREFIX, {@code
 * egypay.prefix}, default {@code egypay}). Nothing is mounted when EGYPAY_ROUTES is false.
 */
@AutoConfiguration(after = EgypayAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({DispatcherServlet.class, FilterRegistrationBean.class})
@ConditionalOnBean(Egypay.class)
public class EgypayWebMvcAutoConfiguration {

  static String prefix(Egypay egypay) {
    String p = egypay.config().prefix;
    int a = 0;
    int b = p.length();
    while (a < b && p.charAt(a) == '/') {
      a++;
    }
    while (b > a && p.charAt(b - 1) == '/') {
      b--;
    }
    return "/" + p.substring(a, b);
  }

  @Bean
  @ConditionalOnMissingBean
  public RouteHandler egypayRouteHandler(Egypay egypay) {
    return new RouteHandler(egypay);
  }

  /** Maps /{prefix}/** to egypay ahead of the application's own mappings. */
  @Bean
  public SimpleUrlHandlerMapping egypayHandlerMapping(Egypay egypay, RouteHandler handler) {
    SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
    mapping.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
    if (egypay.config().routes) {
      mapping.setUrlMap(Map.of(prefix(egypay) + "/**", handler));
    }
    return mapping;
  }

  /** Keeps the raw body of requests to egypay's routes before any other filter reads it. */
  @Bean
  public FilterRegistrationBean<RawBodyFilter> egypayRawBodyFilter(Egypay egypay) {
    FilterRegistrationBean<RawBodyFilter> bean = new FilterRegistrationBean<>(new RawBodyFilter());
    bean.addUrlPatterns(prefix(egypay) + "/*");
    bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
    bean.setName("egypayRawBodyFilter");
    bean.setEnabled(egypay.config().routes);
    return bean;
  }
}
