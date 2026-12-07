package com.quant.finance.execution.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class UserLoggingFilterTest {

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
    MDC.clear();
  }

  @Test
  void putsTheUserInTheMdcForTheRequestOnly() throws Exception {
    SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
        "alice", null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    AtomicReference<String> seen = new AtomicReference<>();

    new UserLoggingFilter().doFilter(new MockHttpServletRequest("GET", "/api/v1/orders"),
        new MockHttpServletResponse(), (req, res) -> seen.set(MDC.get(UserLoggingFilter.MDC_KEY)));

    assertThat(seen.get()).isEqualTo("alice");
    assertThat(MDC.get(UserLoggingFilter.MDC_KEY)).isNull();
  }

  @Test
  void webhookCallsAreLoggedAsTradingView() throws Exception {
    AtomicReference<String> seen = new AtomicReference<>();

    new UserLoggingFilter().doFilter(new MockHttpServletRequest("POST", "/api/v1/alerts/tv-hook"),
        new MockHttpServletResponse(), (req, res) -> seen.set(MDC.get(UserLoggingFilter.MDC_KEY)));

    assertThat(seen.get()).isEqualTo("tradingview");
  }

  @Test
  void webhookTokenIsMaskedInTheLoggedUri() {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/alerts/tv-hook");
    request.setQueryString("a=1&token=s3cret&b=2");

    assertThat(UserLoggingFilter.uri(request)).isEqualTo("/api/v1/alerts/tv-hook?a=1&token=***&b=2");
  }
}
