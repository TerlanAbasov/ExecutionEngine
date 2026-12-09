package com.quant.finance.execution.security;

import com.quant.finance.execution.config.ApplicationProperties;
import java.util.List;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.convert.converter.Converter;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * Turns a verified DecisionEngine token into the caller's authentication.
 * <ul>
 *   <li>A user token: the subject must be an enabled row in app_user; the role comes from that row (not the token),
 *       so disabling a user or changing their role applies here without waiting for the token to expire.</li>
 *   <li>A service token (role SERVICE, subject decision-engine): DecisionEngine's auto-trading. Its optional "act"
 *       claim names the user who triggered the call, and is shown in logs as decision-engine/&lt;user&gt;.</li>
 * </ul>
 */
public class AppUserJwtConverter implements Converter<Jwt, AbstractAuthenticationToken> {

  public static final String ROLE_CLAIM = "role";
  public static final String ACTING_USER_CLAIM = "act";
  private static final Set<String> USER_ROLES = Set.of(Roles.ADMIN, Roles.USER);

  private final AppUserDirectory directory;
  private final String serviceSubject;

  public AppUserJwtConverter(AppUserDirectory directory, ApplicationProperties properties) {
    this.directory = directory;
    this.serviceSubject = properties.getSecurity().getServiceSubject();
  }

  @Override
  public AbstractAuthenticationToken convert(Jwt jwt) {
    String subject = jwt.getSubject();
    String role = jwt.getClaimAsString(ROLE_CLAIM);

    if (Roles.SERVICE.equals(role)) {
      if (!serviceSubject.equals(subject)) {
        throw new BadCredentialsException("Service token for unknown subject " + subject);
      }
      String actingUser = jwt.getClaimAsString(ACTING_USER_CLAIM);
      String name = StringUtils.isBlank(actingUser) ? subject : subject + "/" + actingUser;
      return new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_" + Roles.SERVICE)), name);
    }

    AppUserDirectory.AppUser user;
    try {
      user = directory.find(subject)
          .orElseThrow(() -> new BadCredentialsException("Unknown user " + subject));
    } catch (DataAccessException e) {
      throw new AuthenticationServiceException("User store unavailable", e);
    }
    if (!user.enabled()) {
      throw new DisabledException("User " + subject + " is disabled");
    }
    if (!USER_ROLES.contains(user.role())) {
      throw new BadCredentialsException("User " + subject + " has unknown role " + user.role());
    }
    return new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_" + user.role())),
        user.username());
  }
}
