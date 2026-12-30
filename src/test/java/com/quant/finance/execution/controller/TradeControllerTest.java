package com.quant.finance.execution.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.quant.finance.execution.command.CommandDispatcher;
import com.quant.finance.execution.dto.CommandResult;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.enums.BotCommand;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class TradeControllerTest {

  private CommandDispatcher dispatcher;
  private TradeController controller;

  @BeforeEach
  void setUp() {
    dispatcher = mock(CommandDispatcher.class);
    controller = new TradeController(dispatcher);
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void serviceMayOnlyBuyAndSell() {
    login("decision-engine", "SERVICE");

    ResponseEntity<CommandResult> response = controller.executeCommand(command(BotCommand.CLOSE_ALL));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    verify(dispatcher, never()).dispatch(any());
  }

  @Test
  void aSignalForThePositionAlreadyHeldIsIgnoredWith200NotAnError() {
    login("decision-engine", "SERVICE");
    org.mockito.Mockito.when(dispatcher.dispatch(any())).thenReturn(CommandResult.ignored(
        "ℹ️ Already short 12254 MULL: SELL from kama_trend ignored (it would add to the position)", "t1"));

    ResponseEntity<CommandResult> response = controller.executeCommand(command(BotCommand.SELL));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody().status()).isEqualTo(CommandResult.Status.IGNORED);
  }

  @Test
  void userMayNotRestartTheEngine() {
    login("alice", "USER");

    assertThat(controller.executeCommand(command(BotCommand.RESTART_ENGINE)).getStatusCode())
        .isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void userMayNotDeployTheEngine() {
    login("alice", "USER");

    assertThat(controller.executeCommand(command(BotCommand.DEPLOY_ENGINE)).getStatusCode())
        .isEqualTo(HttpStatus.FORBIDDEN);
    verify(dispatcher, never()).dispatch(any());
  }

  @Test
  void refusalIs422AndTheCallerIsRecorded() {
    login("alice", "USER");
    when(dispatcher.dispatch(any())).thenReturn(CommandResult.rejected("❌ no", "t1"));
    TradeCommandDto buy = command(BotCommand.BUY);

    ResponseEntity<CommandResult> response = controller.executeCommand(buy);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    assertThat(buy.getRequestedBy()).isEqualTo("alice");
  }

  @Test
  void adminMayCloseAll() {
    login("root", "ADMIN");
    when(dispatcher.dispatch(any())).thenReturn(CommandResult.accepted("ok", "t1"));

    assertThat(controller.executeCommand(command(BotCommand.CLOSE_ALL)).getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  private static void login(String name, String role) {
    SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
        name, null, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
  }

  private static TradeCommandDto command(BotCommand command) {
    TradeCommandDto dto = new TradeCommandDto();
    dto.setCommand(command);
    return dto;
  }
}
