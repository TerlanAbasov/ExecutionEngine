package com.quant.finance.execution.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class AppUserDirectoryTest {

  @Test
  @SuppressWarnings("unchecked")
  void cachesLookupsUntilTheyExpire() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.query(anyString(), any(RowMapper.class), eq("alice")))
        .thenReturn(List.of(new AppUserDirectory.AppUser("alice", "USER", true)));
    AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-07T10:00:00Z"));
    Clock clock = new Clock() {
      @Override
      public ZoneOffset getZone() {
        return ZoneOffset.UTC;
      }

      @Override
      public Clock withZone(java.time.ZoneId zone) {
        return this;
      }

      @Override
      public Instant instant() {
        return now.get();
      }
    };
    AppUserDirectory directory = new AppUserDirectory(jdbc, "public", 30, clock);

    assertThat(directory.find("alice")).isPresent();
    now.set(now.get().plusSeconds(10));
    assertThat(directory.find("alice")).isPresent();
    verify(jdbc, times(1)).query(anyString(), any(RowMapper.class), eq("alice"));

    now.set(now.get().plusSeconds(30));
    directory.find("alice");
    verify(jdbc, times(2)).query(anyString(), any(RowMapper.class), eq("alice"));
  }

  @Test
  void blankUsernameIsNobody() {
    AppUserDirectory directory = new AppUserDirectory(mock(JdbcTemplate.class), "public", 30, Clock.systemUTC());

    assertThat(directory.find(" ")).isEmpty();
  }
}
