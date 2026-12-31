package com.quant.finance.execution.security;

import static com.quant.finance.execution.security.Roles.ADMIN;
import static com.quant.finance.execution.security.Roles.SERVICE;
import static com.quant.finance.execution.security.Roles.USER;

import com.quant.finance.execution.config.ApplicationProperties;
import java.nio.charset.StandardCharsets;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Stateless API security. Callers send "Authorization: Bearer &lt;jwt&gt;" signed by DecisionEngine (same HS256 secret);
 * {@link AppUserJwtConverter} checks the user against app_user. Rules:
 * <ul>
 *   <li>open: the TradingView webhook (checked by its own shared secret), health, API docs</li>
 *   <li>SERVICE (DecisionEngine auto-trading): trade commands, engine status and market data only</li>
 *   <li>ADMIN: strategy and kill-switch changes, engine restart/stop/start, close-all, cancel-all</li>
 *   <li>USER or ADMIN: everything else under /api</li>
 * </ul>
 * Which trade commands each role may send is checked in TradeController.
 */
@Configuration
public class SecurityConfig {

  private static final int MIN_SECRET_BYTES = 32;

  @Bean
  public SecurityFilterChain apiSecurity(HttpSecurity http, AppUserDirectory directory,
                                         ApplicationProperties properties) throws Exception {
    AuditingAuthenticationEntryPoint entryPoint = new AuditingAuthenticationEntryPoint();
    http.csrf(AbstractHttpConfigurer::disable) // bearer tokens only, no cookies: nothing for CSRF to ride on
        .cors(AbstractHttpConfigurer::disable) // EngineUI reaches this app through its own proxy (same origin)
        .httpBasic(AbstractHttpConfigurer::disable)
        .formLogin(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable)
        .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .exceptionHandling(ex -> ex.authenticationEntryPoint(entryPoint))
        .authorizeHttpRequests(auth -> auth
            .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/v1/alerts/tv-hook").permitAll()
            .requestMatchers("/error", "/actuator/health/**", "/v3/api-docs/**", "/swagger-ui/**",
                "/swagger-ui.html").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/v1/trades/command").hasAnyRole(SERVICE, USER, ADMIN)
            .requestMatchers(HttpMethod.GET, "/api/v1/engine/status").hasAnyRole(SERVICE, USER, ADMIN)
            .requestMatchers(HttpMethod.GET, "/api/v1/market-data/**").hasAnyRole(SERVICE, USER, ADMIN)
            .requestMatchers(HttpMethod.PUT, "/api/v1/market-data/subscriptions/**").hasAnyRole(SERVICE, ADMIN)
            .requestMatchers(HttpMethod.POST, "/api/v1/market-data/subscriptions/*/*/restart")
            .hasAnyRole(SERVICE, ADMIN)

            .requestMatchers(HttpMethod.GET, "/api/v1/strategies/**", "/api/v1/kill-switches/**")
            .hasAnyRole(USER, ADMIN)
            .requestMatchers("/api/v1/strategies/**", "/api/v1/kill-switches/**").hasRole(ADMIN)
            .requestMatchers(HttpMethod.POST, "/api/v1/engine/**").hasRole(ADMIN)
            .requestMatchers(HttpMethod.PUT, "/api/v1/end-of-day-close").hasRole(ADMIN)
            .requestMatchers(HttpMethod.PUT, "/api/v1/params/**").hasRole(ADMIN)
            .requestMatchers(HttpMethod.POST, "/api/v1/params/**").hasRole(ADMIN)
            .requestMatchers(HttpMethod.POST, "/api/v1/positions/close-all", "/api/v1/orders/cancel-open")
            .hasRole(ADMIN)

            .requestMatchers("/api/**").hasAnyRole(USER, ADMIN)
            .anyRequest().authenticated())
        .oauth2ResourceServer(oauth -> oauth
            .authenticationEntryPoint(entryPoint)
            .jwt(jwt -> jwt.jwtAuthenticationConverter(new AppUserJwtConverter(directory, properties))));
    // after the token is read, so the request's log lines and audit line carry the user
    http.addFilterAfter(new UserLoggingFilter(), BearerTokenAuthenticationFilter.class);
    return http.build();
  }

  @Bean
  public JwtDecoder jwtDecoder(ApplicationProperties properties) {
    String secret = properties.getSecurity().getJwtSecret();
    byte[] bytes = secret == null ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
    if (bytes.length < MIN_SECRET_BYTES) {
      throw new IllegalStateException("application.security.jwt-secret must be at least " + MIN_SECRET_BYTES
          + " bytes and equal DecisionEngine's (set EXECUTION_ENGINE_JWT_SECRET in prod)");
    }
    SecretKey key = new SecretKeySpec(bytes, "HmacSHA256");
    NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
    decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
        JwtValidators.createDefaultWithIssuer(properties.getSecurity().getIssuer())));
    return decoder;
  }

}
