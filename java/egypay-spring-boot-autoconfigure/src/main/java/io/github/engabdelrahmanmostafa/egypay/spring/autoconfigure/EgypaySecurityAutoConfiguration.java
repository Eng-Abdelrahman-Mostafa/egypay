package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.AdminGate;
import io.github.engabdelrahmanmostafa.egypay.Config;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.configuration.WebSecurityCustomizer;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

/**
 * egypay with Spring Security: the provider-facing routes stay out of the security filter chain
 * (providers send neither sessions nor CSRF tokens, and their signatures are checked by egypay),
 * and the routing admin routes, which do go through the application's chain, are admitted by {@link
 * SpringSecurityAdminGate} unless the application provides its own {@link AdminGate}.
 */
@AutoConfiguration(before = EgypayAutoConfiguration.class)
@ConditionalOnClass(SecurityContextHolder.class)
public class EgypaySecurityAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean(AdminGate.class)
  public SpringSecurityAdminGate egypayAdminGate(EgypayProperties properties) {
    return new SpringSecurityAdminGate(properties.getAdminAuthority());
  }

  /** Leaves /{prefix}/webhooks, callback, return and transactions out of the filter chain. */
  @Configuration(proxyBeanMethods = false)
  @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
  @ConditionalOnClass({WebSecurityCustomizer.class, PathPatternRequestMatcher.class})
  @ConditionalOnProperty(name = "egypay.security.ignore-provider-routes", matchIfMissing = true)
  static class ProviderRoutesConfiguration {
    @Bean
    WebSecurityCustomizer egypayWebSecurityCustomizer(Config config) {
      String prefix = "/" + config.prefix.replaceAll("^/+|/+$", "");
      return web ->
          web.ignoring()
              .requestMatchers(
                  PathPatternRequestMatcher.withDefaults().matcher(prefix + "/webhooks/**"),
                  PathPatternRequestMatcher.withDefaults().matcher(prefix + "/callback"),
                  PathPatternRequestMatcher.withDefaults().matcher(prefix + "/callback/**"),
                  PathPatternRequestMatcher.withDefaults().matcher(prefix + "/return/**"),
                  PathPatternRequestMatcher.withDefaults().matcher(prefix + "/transactions/**"));
    }
  }
}
