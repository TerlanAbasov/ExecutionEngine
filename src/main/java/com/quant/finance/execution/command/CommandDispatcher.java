package com.quant.finance.execution.command;

import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.dto.CommandResult;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.service.EngineService;
import com.quant.finance.execution.service.NotificationService;
import com.quant.finance.execution.service.OrderService;
import com.quant.finance.execution.service.PositionCloseService;
import com.quant.finance.execution.service.PositionService;
import com.quant.finance.execution.service.TradeService;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class CommandDispatcher {
  private final IBClient iBClient;
  private final TradeService tradeService;
  private final ApplicationProperties properties;
  private final OrderService orderService;
  private final NotificationService notificationService;
  private final PositionService positionService;
  private final EngineService engineService;
  private final Tracer tracer;

  /**
   * Runs one command. ACCEPTED means the engine took it; orders and IB answers follow asynchronously and can be
   * traced by the returned traceId.
   */
  public CommandResult dispatch(TradeCommandDto commandDto) {
    log.info("TradeCommand received from {}: {}", commandDto.getRequestedBy(), commandDto);
    String traceId = currentTraceId();
    try {
      return switch (commandDto.getCommand()) {
        case POSITIONS -> {
          positionService.sendPositions();
          yield CommandResult.accepted("📊 Open Positions will be sent", traceId);
        }
        case SYNC_POSITIONS -> {
          positionService.syncronizePositions();
          yield CommandResult.accepted("📊 Positions will be synchronized", traceId);
        }
        case PNL -> {
          iBClient.requestPnl();
          yield CommandResult.accepted("📊 PnL will be sent", traceId);
        }
        case CANCEL_PNL -> {
          iBClient.cancelPnl();
          yield CommandResult.accepted("📊 PnL will be cancelled", traceId);
        }
        case PNL_SINGLE -> {
          iBClient.requestSinglePnl(Integer.parseInt(commandDto.getIdentifier()));
          yield CommandResult.accepted("📊 PnL Single will be sent", traceId);
        }
        case BUY -> trade(tradeService.buy(commandDto), "📊 Symbol will be bought", traceId);
        case SELL -> trade(tradeService.sell(commandDto), "📊 Symbol will be sold", traceId);
        case CLOSE_POSITION -> {
          String symbol = commandDto.getIdentifier() == null ? "" : commandDto.getIdentifier().trim().toUpperCase(
              java.util.Locale.ROOT);
          if (symbol.isEmpty()) {
            yield CommandResult.rejected("❌ Which symbol? /close SYMBOL", traceId);
          }
          try {
            yield CommandResult.accepted("🔻 " + tradeService.closePosition(symbol, commandDto.getRequestedBy()),
                traceId);
          } catch (PositionCloseService.CloseRefusedException e) {
            yield CommandResult.rejected("❌ " + e.getMessage(), traceId);
          }
        }
        case CLOSE_ALL -> {
          List<String> results = tradeService.closeAllPositions(commandDto);
          yield CommandResult.accepted("📊 " + String.join("; ", results), traceId);
        }
        case START_ACCOUNT_SUMMARY -> {
          iBClient.requestAccountSummary();
          yield CommandResult.accepted("📊 Account Summary will be sent", traceId);
        }
        case STOP_ACCOUNT_SUMMARY -> {
          iBClient.cancelAccountSummary();
          yield CommandResult.accepted("📊 Account Summary stopped", traceId);
        }
        case START_ACCOUNT_UPDATES -> {
          iBClient.requestAccountUpdates();
          yield CommandResult.accepted("📊 Account Updates started", traceId);
        }
        case STOP_ACCOUNT_UPDATES -> {
          iBClient.cancelAccountUpdates();
          yield CommandResult.accepted("📊 Account Updates stopped", traceId);
        }
        case OPEN_ORDERS -> {
          iBClient.requestOpenOrders();
          yield CommandResult.accepted("📊 Open Orders will be sent", traceId);
        }
        case CANCEL_ORDER -> {
          orderService.cancelOrderBy(commandDto.getIdentifier());
          yield CommandResult.accepted("📊 Order will be cancelled", traceId);
        }
        case CANCEL_OPEN_ORDERS -> {
          orderService.cancelOpenOrders();
          yield CommandResult.accepted("📊 Open Orders will be cancelled", traceId);
        }
        case RESTART_ENGINE -> {
          engineService.restartEngine();
          yield CommandResult.accepted("Restarting Engine...", traceId);
        }
        case STOP_ENGINE -> {
          engineService.stopEngine();
          yield CommandResult.accepted("Stopping Engine...", traceId);
        }
        case START_ENGINE -> {
          engineService.startEngine();
          yield CommandResult.accepted("Starting Engine...", traceId);
        }
        case DEPLOY_ENGINE -> {
          engineService.deployEngine();
          yield CommandResult.accepted("🚀 Deploying latest main: pull, build, restart if anything changed...", traceId);
        }
        case UNKNOWN -> {
          String message = "Unknown command : " + commandDto.getCommand();
          log.warn(message);
          notificationService.notify(message);
          yield CommandResult.rejected(message, traceId);
        }
      };
    } catch (Exception e) {
      log.error("Error dispatching command={}", commandDto, e);
      return CommandResult.failed("❌ Error while executing command: " + e.getMessage(), traceId);
    }
  }

  private static CommandResult trade(Optional<com.quant.finance.execution.service.StrategyService.Refusal> refusal,
                                     String acceptedMessage, String traceId) {
    return refusal
        .map(r -> r.ignored()
            ? CommandResult.ignored("ℹ️ " + r.reason(), traceId)
            : CommandResult.rejected("❌ " + r.reason(), traceId))
        .orElseGet(() -> CommandResult.accepted(acceptedMessage, traceId));
  }

  private String currentTraceId() {
    Span span = tracer.currentSpan();
    return span != null ? span.context().traceId() : null;
  }
}
