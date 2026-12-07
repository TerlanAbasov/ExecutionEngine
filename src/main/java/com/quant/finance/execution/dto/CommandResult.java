package com.quant.finance.execution.dto;

/**
 * What a trade command returns. ACCEPTED: the engine took it (orders go out asynchronously, follow them by traceId);
 * REJECTED: refused by a rule (strategy, position, kill switch, permissions); FAILED: an error while handling it.
 */
public record CommandResult(Status status, String message, String traceId) {

  public enum Status { ACCEPTED, REJECTED, FAILED }

  public static CommandResult accepted(String message, String traceId) {
    return new CommandResult(Status.ACCEPTED, message, traceId);
  }

  public static CommandResult rejected(String message, String traceId) {
    return new CommandResult(Status.REJECTED, message, traceId);
  }

  public static CommandResult failed(String message, String traceId) {
    return new CommandResult(Status.FAILED, message, traceId);
  }
}
