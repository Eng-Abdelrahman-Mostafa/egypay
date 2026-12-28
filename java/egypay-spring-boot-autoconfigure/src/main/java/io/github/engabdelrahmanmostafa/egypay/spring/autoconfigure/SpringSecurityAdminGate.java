package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.AdminGate;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The routing admin gate with Spring Security: the request's authenticated principal must hold the
 * configured authority ({@code egypay.admin-authority}, default {@code ROLE_EGYPAY_ADMIN}); the
 * actor is the principal's name. The routing admin routes go through the application's security
 * filter chain, which authenticates the request.
 */
public final class SpringSecurityAdminGate implements AdminGate {
  private final String authority;

  public SpringSecurityAdminGate(String authority) {
    this.authority = authority;
  }

  @Override
  public String admit(Request request, Ctx ctx) {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
      return null;
    }
    for (GrantedAuthority granted : auth.getAuthorities()) {
      if (authority.equals(granted.getAuthority())) {
        return auth.getName();
      }
    }
    return null;
  }
}
