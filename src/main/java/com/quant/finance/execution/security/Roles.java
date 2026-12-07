package com.quant.finance.execution.security;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The roles a caller can have. ADMIN and USER come from DecisionEngine's app_user table; SERVICE is DecisionEngine
 * itself (auto-trading), which authenticates with a token it signs for its own subject.
 */
public final class Roles {

  public static final String ADMIN = "ADMIN";
  public static final String USER = "USER";
  public static final String SERVICE = "SERVICE";

  private Roles() {
  }

  /** The caller's name for logs and audit columns: a username, "decision-engine", or "anonymous". */
  public static String currentUsername() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
      return "anonymous";
    }
    return auth.getName();
  }

  public static boolean currentHas(String role) {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null) {
      return false;
    }
    String authority = "ROLE_" + role;
    for (GrantedAuthority granted : auth.getAuthorities()) {
      if (authority.equals(granted.getAuthority())) {
        return true;
      }
    }
    return false;
  }
}
