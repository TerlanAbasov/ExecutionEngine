package com.quant.finance.execution.service;

import com.ib.client.ContractDetails;
import com.ib.client.Types;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.entity.AlertEntity;
import com.quant.finance.execution.entity.StrategyEntity;
import com.quant.finance.execution.model.Position;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class TradeService {
  @Lazy
  @Autowired
  private TradeExecutorFactory factory;
  @Lazy
  @Autowired
  private StrategyService strategyService;

  @Lazy
  @Autowired
  private PositionCloseService positionCloseService;

  public void trade(AlertEntity alert,
                    StrategyEntity strategy,
                    ContractDetails contractDetails,
                    Position existingPosition) {

    TradeExecutor executor = factory.resolve(contractDetails.contract().secType());
    executor.trade(alert, strategy, contractDetails, existingPosition);
  }

  public void trade(TradeCommandDto tradeCommandDto,
                    StrategyEntity strategy,
                    ContractDetails contractDetails,
                    Position existingPosition) {

    TradeExecutor executor = factory.resolve(contractDetails.contract().secType());
    executor.trade(tradeCommandDto, strategy, contractDetails, existingPosition);
  }

  public Optional<StrategyService.Refusal> buy(TradeCommandDto commandDto) {
    return strategyService.executeStrategy(commandDto);
/*    Types.SecType secType = Types.SecType.STK;

    TradeExecutor executor = factory.resolve(secType);
    executor.buy(commandDto)*/
  }

  public Optional<StrategyService.Refusal> sell(TradeCommandDto commandDto) {
    return strategyService.executeStrategy(commandDto);
    /*Types.SecType secType = Types.SecType.STK;

    TradeExecutor executor = factory.resolve(secType);
    executor.sell(commandDto);*/
  }

  /** Closes every open stock position at market; returns one line per symbol. */
  /** Closes one symbol's whole position at market (its working orders cancelled first); returns what was sent. */
  public String closePosition(String symbol, String requestedBy) {
    return positionCloseService.close(symbol, requestedBy);
  }

  public List<String> closeAllPositions(TradeCommandDto commandDto) {
    return positionCloseService.closeAll(commandDto.getRequestedBy());
  }
}