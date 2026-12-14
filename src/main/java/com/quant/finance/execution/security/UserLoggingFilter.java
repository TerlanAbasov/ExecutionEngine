package com.quant.finance.execution.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts the caller's name into the MDC as "user", so every log line written while serving the request shows who made
 * it, and writes one AUDIT line per API request: user, method, URI, status, client IP and duration. Runs in the security chain
 * right after the bearer-token filter, so the user is known. Requests whose token is refused never get here; they are
 * logged by {@link AuditingAuthenticationEntryPoint}. Not a @Component: SecurityConfig adds it to the chain itself.
 */
@Slf4j
public class UserLoggingFilter extends OncePerRequestFilter {

  public static final String MDC_KEY = "user";
  static final String WEBHOOK_CALLER = "tradingview";
  private static final String WEBHOOK_PATH = "/api/v1/alerts/tv-hook";

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String user = callerName(request);
    String previous = MDC.get(MDC_KEY);
    MDC.put(MDC_KEY, user);
    long started = System.nanoTime();
    try {
      chain.doFilter(request, response);
    } finally {
      // a refused token is already audited by AuditingAuthenticationEntryPoint
      boolean refusedAnonymous = "anonymous".equals(user) && response.getStatus() == 401;
      if (request.getRequestURI().startsWith("/api/") && !refusedAnonymous) {
        long millis = (System.nanoTime() - started) / 1_000_000;
        log.info("AUDIT user={} {} {} -> {} from {} ({} ms)", user, request.getMethod(), uri(request),
            response.getStatus(), request.getRemoteAddr(), millis);
      }
      if (previous == null) {
        MDC.remove(MDC_KEY);
      } else {
        MDC.put(MDC_KEY, previous);
      }
    }
  }

  private static String callerName(HttpServletRequest request) {
    String user = Roles.currentUsername();
    if ("anonymous".equals(user) && WEBHOOK_PATH.equals(request.getRequestURI())) {
      return WEBHOOK_CALLER;
    }
    return user;
  }

  /** The URI with its query, minus a webhook ?token= so the shared secret never reaches the logs. */
  static String uri(HttpServletRequest request) {
    String query = request.getQueryString();
    if (query == null) {
      return request.getRequestURI();
    }
    String safeQuery = query.replaceAll("(^|&)token=[^&]*", "$1token=***");
    return request.getRequestURI() + "?" + safeQuery;
  }
}
