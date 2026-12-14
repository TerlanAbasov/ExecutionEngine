package com.quant.finance.execution.dto.api;

import java.time.Instant;
import java.util.List;

/**
 * The live bar streams DecisionEngine asked for. {@code clients}: connections on the event stream.
 *
 * @param streams one per asked-for symbol and timeframe, in that order
 */
public record MarketSubscriptionsDto(int maxStreams, int clients, List<Stream> streams) {

  /**
   * One stream. {@code state}: STREAMING, OPENING (waiting for IB), WAITING (not open yet: IB disconnected or the
   * stream limit reached) or RETRYING (failed; {@code error} says why, it reopens after a pause).
   * {@code lastUpdateAt}: IB's last update; {@code lastClosedBar}: start time of the newest bar sent as closed.
   */
  public record Stream(String symbol, String timeframe, String state, Instant lastUpdateAt, Instant lastClosedBar,
                       String error) {
  }
}
