package com.quant.finance.execution.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import lombok.ToString;

@Data
public class TVAlertDto {
  private String ticker;
  private String buy;
  private String sell;
  private String peerTicker;
  private String assetClass;
  private String strategy;
  private String routing;
  private String exchange;
  private String interval;
  private String time;
  private String timenow;
  private String volume;
  private String open;
  private String close;
  private String high;
  private String low;
  private String quote;
  private String base;
  private String plot0;
  private String plot1;
  /** The webhook's shared secret. Read from the request but never written out (stored JSON, Telegram) or logged. */
  @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
  @ToString.Exclude
  private String secret;
}
