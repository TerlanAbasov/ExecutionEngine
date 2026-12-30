package com.quant.finance.execution.dto;

/**
 * What a trade command returns. ACCEPTED: the engine took it (orders go out asynchronously, follow them by traceId);
 * REJECTED: refused by a rule (strategy, position, kill switch, permissions); FAILED: an error while handling it;
 * IGNORED: nothing to do, the account already holds the position the signal asks for (answered with 200).
 */
public record CommandResult(Status status, String message, String traceId) {

  public enum Status { ACCEPTED, REJECTED, FAILED, IGNORED }

  public static CommandResult accepted(String message, String traceId) {
    return new CommandResult(Status.ACCEPTED, message, traceId);
  }

  public static CommandResult rejected(String message, String traceId) {
    return new CommandResult(Status.REJECTED, message, traceId);
  }

  public static CommandResult ignored(String message, String traceId) {
    return new CommandResult(Status.IGNORED, message, traceId);
  }

  public static CommandResult failed(String message, String traceId) {
    return new CommandResult(Status.FAILED, message, traceId);
  }
}
