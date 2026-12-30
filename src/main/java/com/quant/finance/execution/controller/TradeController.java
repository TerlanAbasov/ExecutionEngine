package com.quant.finance.execution.controller;

import static com.quant.finance.execution.enums.BotCommand.BUY;
import static com.quant.finance.execution.enums.BotCommand.CANCEL_OPEN_ORDERS;
import static com.quant.finance.execution.enums.BotCommand.CLOSE_ALL;
import static com.quant.finance.execution.enums.BotCommand.DEPLOY_ENGINE;
import static com.quant.finance.execution.enums.BotCommand.RESTART_ENGINE;
import static com.quant.finance.execution.enums.BotCommand.SELL;
import static com.quant.finance.execution.enums.BotCommand.START_ENGINE;
import static com.quant.finance.execution.enums.BotCommand.STOP_ENGINE;

import com.quant.finance.execution.command.CommandDispatcher;
import com.quant.finance.execution.dto.CommandResult;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.enums.BotCommand;
import com.quant.finance.execution.security.Roles;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Runs a trade/engine command. Answers JSON {status, message, traceId}: 200 ACCEPTED or IGNORED (already holding what the signal asks for), 422 REJECTED (a rule refused
 * it), 403 when the caller's role may not send that command, 500 FAILED.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/trades")
@RequiredArgsConstructor
public class TradeController {

  /** DecisionEngine's auto-trading may only open/close through strategies. */
  private static final Set<BotCommand> SERVICE_COMMANDS = EnumSet.of(BUY, SELL);
  /** Account-wide or process-wide actions: admins only. */
  private static final Set<BotCommand> ADMIN_COMMANDS =
      EnumSet.of(CLOSE_ALL, CANCEL_OPEN_ORDERS, RESTART_ENGINE, STOP_ENGINE, START_ENGINE, DEPLOY_ENGINE);

  private final CommandDispatcher commandDispatcher;

  @PostMapping("/command")
  public ResponseEntity<CommandResult> executeCommand(@RequestBody TradeCommandDto commandDto) {
    commandDto.setRequestedBy(Roles.currentUsername());
    if (commandDto.getCommand() == null) {
      return ResponseEntity.badRequest().body(CommandResult.rejected("command is required", null));
    }
    Optional<String> denied = denial(commandDto.getCommand());
    if (denied.isPresent()) {
      log.warn("Command {} denied for {}: {}", commandDto.getCommand(), commandDto.getRequestedBy(), denied.get());
      return ResponseEntity.status(HttpStatus.FORBIDDEN).body(CommandResult.rejected(denied.get(), null));
    }

    CommandResult result = commandDispatcher.dispatch(commandDto);
    HttpStatus status = switch (result.status()) {
      case ACCEPTED, IGNORED -> HttpStatus.OK;
      case REJECTED -> HttpStatus.UNPROCESSABLE_CONTENT;
      case FAILED -> HttpStatus.INTERNAL_SERVER_ERROR;
    };
    return ResponseEntity.status(status).body(result);
  }

  private static Optional<String> denial(BotCommand command) {
    if (Roles.currentHas(Roles.SERVICE)) {
      return SERVICE_COMMANDS.contains(command)
          ? Optional.empty()
          : Optional.of("DecisionEngine may only send BUY and SELL, not " + command);
    }
    if (ADMIN_COMMANDS.contains(command) && !Roles.currentHas(Roles.ADMIN)) {
      return Optional.of(command + " needs the ADMIN role");
    }
    return Optional.empty();
  }
}
