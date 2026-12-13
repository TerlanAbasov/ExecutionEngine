package com.quant.finance.execution.dto.api;

import java.util.Map;

/** Latest price per symbol; symbols IB had no price for are left out. */
public record MarketPricesDto(String source, Map<String, Double> prices) {
}
