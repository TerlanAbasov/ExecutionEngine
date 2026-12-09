package com.quant.finance.execution.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.quant.finance.execution.config.ApplicationProperties;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

class AppUserJwtConverterTest {

  private AppUserDirectory directory;
  private AppUserJwtConverter converter;

  @BeforeEach
  void setUp() {
    directory = mock(AppUserDirectory.class);
    converter = new AppUserJwtConverter(directory, new ApplicationProperties());
  }

  @Test
  void roleComesFromAppUserNotFromTheToken() {
    when(directory.find("alice")).thenReturn(Optional.of(new AppUserDirectory.AppUser("alice", "USER", true)));

    AbstractAuthenticationToken auth = converter.convert(token("alice", "ADMIN", null));

    assertThat(auth.getName()).isEqualTo("alice");
    assertThat(auth.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_USER");
  }

  @Test
  void disabledUserIsRefused() {
    when(directory.find("bob")).thenReturn(Optional.of(new AppUserDirectory.AppUser("bob", "ADMIN", false)));

    assertThatThrownBy(() -> converter.convert(token("bob", "ADMIN", null))).isInstanceOf(DisabledException.class);
  }

  @Test
  void unknownUserIsRefused() {
    when(directory.find("ghost")).thenReturn(Optional.empty());

    assertThatThrownBy(() -> converter.convert(token("ghost", "ADMIN", null)))
        .isInstanceOf(BadCredentialsException.class);
  }

  @Test
  void unreachableUserStoreIsAnAuthenticationError() {
    when(directory.find("alice")).thenThrow(new DataAccessResourceFailureException("down"));

    assertThatThrownBy(() -> converter.convert(token("alice", "USER", null)))
        .isInstanceOf(AuthenticationServiceException.class);
  }

  @Test
  void serviceTokenNamesTheActingUser() {
    AbstractAuthenticationToken auth = converter.convert(token("decision-engine", "SERVICE", "alice"));

    assertThat(auth.getName()).isEqualTo("decision-engine/alice");
    assertThat(auth.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_SERVICE");
  }

  @Test
  void serviceTokenWithoutActingUserIsJustTheService() {
    assertThat(converter.convert(token("decision-engine", "SERVICE", null)).getName()).isEqualTo("decision-engine");
  }

  @Test
  void serviceRoleForAnotherSubjectIsRefused() {
    assertThatThrownBy(() -> converter.convert(token("alice", "SERVICE", null)))
        .isInstanceOf(BadCredentialsException.class);
  }

  private static Jwt token(String subject, String role, String actingUser) {
    Jwt.Builder builder = Jwt.withTokenValue("t").header("alg", "HS256").subject(subject)
        .issuer("decision-engine").issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60))
        .claim(AppUserJwtConverter.ROLE_CLAIM, role);
    if (actingUser != null) {
      builder.claim(AppUserJwtConverter.ACTING_USER_CLAIM, actingUser);
    }
    return builder.build();
  }
}
