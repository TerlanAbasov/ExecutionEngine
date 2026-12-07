package com.quant.finance.execution.security;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.web.AuthenticationEntryPoint;

/** Answers 401 like Spring's bearer-token entry point, and writes an AUDIT line saying why the caller was refused. */
@Slf4j
public class AuditingAuthenticationEntryPoint implements AuthenticationEntryPoint {

  private final BearerTokenAuthenticationEntryPoint delegate = new BearerTokenAuthenticationEntryPoint();

  @Override
  public void commence(HttpServletRequest request, HttpServletResponse response,
                       AuthenticationException authException) throws IOException, ServletException {
    delegate.commence(request, response, authException);
    log.warn("AUDIT user=unauthenticated {} {} -> {} from {} ({})", request.getMethod(),
        UserLoggingFilter.uri(request), response.getStatus(), request.getRemoteAddr(),
        authException.getMessage());
  }
}
