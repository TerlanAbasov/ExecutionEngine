package com.quant.finance.execution.marketdata;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** A market-data request that failed, with the HTTP status the API answers it with. */
public class MarketDataException extends ResponseStatusException {

  /** IB code 162 with this text: too many historical requests, retry later. */
  private final boolean pacingViolation;

  public MarketDataException(HttpStatus status, String reason) {
    this(status, reason, false);
  }

  private MarketDataException(HttpStatus status, String reason, boolean pacingViolation) {
    super(status, reason);
    this.pacingViolation = pacingViolation;
  }

  public static MarketDataException pacing(String reason) {
    return new MarketDataException(HttpStatus.TOO_MANY_REQUESTS, reason, true);
  }

  public boolean isPacingViolation() {
    return pacingViolation;
  }
}
