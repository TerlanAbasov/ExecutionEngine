package com.quant.finance.execution.dto;

import com.ib.client.OrderType;
import com.ib.client.Types.Action;
import com.ib.client.Types.TimeInForce;
import com.quant.finance.execution.enums.BotCommand;
import java.math.BigDecimal;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@ToString
public class TradeCommandDto {
  private BotCommand command;
  private String identifier;
  private String strategy;
  private Action action;
  private Double quantity;
  private OrderType orderType;
  private Double limitPrice;
  private TimeInForce tif;
  private BigDecimal open;
  private BigDecimal close;
  private BigDecimal low;
  private BigDecimal high;
  private Long chatId;
  /**
   * Allow the order outside regular hours (pre-market, after-hours): only for a limit order, which IB then sends
   * with outsideRth. DecisionEngine sets it in its extended-hours session.
   */
  private Boolean outsideRth;
  private String rawText;
  /** Who sent the command; set by the engine (controller / Telegram handler), never read from the request. */
  @JsonProperty(access = JsonProperty.Access.READ_ONLY)
  private String requestedBy;

  public TradeCommandDto(BotCommand command, Long chatId, String rawText) {
    this.command = command;
    this.chatId = chatId;
    this.rawText = rawText;
  }
}
