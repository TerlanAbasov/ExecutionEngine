package com.quant.finance.execution.dto.api;

import java.time.Instant;
import java.util.List;

/** What EngineUI's header and DecisionEngine need to know: is the engine connected and allowed to trade. */
public record EngineStatusDto(boolean connected, String gatewayHost, Integer gatewayPort, Integer clientId,
                              String accountId, Instant startedAt, long uptimeSeconds, String serviceName,
                              int openPositions, boolean tradingBlocked, List<String> blockingKillSwitches,
                              String user, List<String> roles) {
}
