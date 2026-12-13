package com.quant.finance.execution.controller;

import com.quant.finance.execution.dto.api.PositionDto;
import com.quant.finance.execution.security.Roles;
import com.quant.finance.execution.service.AccountService;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.model.Position;
import com.quant.finance.execution.service.PositionCloseService;
import com.quant.finance.execution.service.PositionService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class PositionController {

  private final PositionService positionService;
  private final PositionCloseService positionCloseService;
  private final AccountService accountService;
  private final ApplicationProperties properties;
  @Lazy
  @Autowired
  private IBClient ibClient;

  @GetMapping("/positions")
  public List<PositionDto> positions() {
    return positionService.getAll().stream().map(PositionDto::of).toList();
  }

  /** Asks IB for the positions again (answers arrive within a second or two). */
  @PostMapping("/positions/sync")
  public Map<String, String> sync() {
    positionService.syncronizePositions();
    return Map.of("message", "Position sync requested");
  }

  /** Cancels the symbol's working orders, then closes the position at market. */
  @PostMapping("/positions/{symbol}/close")
  public Map<String, String> close(@PathVariable String symbol) {
    return Map.of("message", positionCloseService.close(symbol.trim().toUpperCase(Locale.ROOT), Roles.currentUsername()));
  }

  /** Closes every stock position at market. ADMIN only. */
  @PostMapping("/positions/close-all")
  public Map<String, List<String>> closeAll() {
    return Map.of("results", positionCloseService.closeAll(Roles.currentUsername()));
  }

  /**
   * Account figures (from IB's account summary, once it has been started) and PnL totals over the open positions.
   */
  @GetMapping("/account")
  public Map<String, Object> account() {
    double daily = 0;
    double unrealized = 0;
    double realized = 0;
    double value = 0;
    for (Position p : positionService.getAll()) {
      daily += nz(p.getDailyPnL());
      unrealized += nz(p.getUnrealizedPnl());
      realized += nz(p.getRealizedPnl());
      value += nz(p.getValue());
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("accountId", properties.getAccount().getId());
    body.put("summary", accountService.getSummary());
    body.put("positionsDailyPnl", daily);
    body.put("positionsUnrealizedPnl", unrealized);
    body.put("positionsRealizedPnl", realized);
    body.put("positionsMarketValue", value);
    return body;
  }

  /** Starts IB's account summary (it then refreshes itself every few minutes) and re-syncs positions. */
  @PostMapping("/account/refresh")
  public Map<String, String> refreshAccount() {
    ibClient.requestAccountSummary();
    positionService.syncronizePositions();
    return Map.of("message", "Account summary and positions requested");
  }

  private static double nz(Double value) {
    return value == null ? 0 : value;
  }
}
