package com.quant.finance.execution.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.quant.finance.execution.dto.api.MarketBarsDto;
import com.quant.finance.execution.dto.api.MarketSubscriptionRequest;
import com.quant.finance.execution.marketdata.BarSize;
import com.quant.finance.execution.marketdata.IbMarketDataService;
import com.quant.finance.execution.marketdata.LiveBarFeed;
import com.quant.finance.execution.marketdata.MarketBar;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class MarketDataControllerTest {

  private static final Instant FROM = Instant.parse("2026-12-07T14:00:00Z");
  private static final Instant TO = Instant.parse("2026-12-08T14:00:00Z");

  private final IbMarketDataService service = mock(IbMarketDataService.class);
  private final LiveBarFeed feed = mock(LiveBarFeed.class);
  private final MarketDataController controller = new MarketDataController(service, feed,
      mock(com.quant.finance.execution.marketdata.MarketHoursService.class));

  @Test
  void barsNormaliseTheSymbolAndTimeframeAndCarryIsoTimes() {
    when(service.historicalBars("AAPL", BarSize.MIN1, FROM, TO))
        .thenReturn(List.of(new MarketBar(FROM, 1, 2, 0.5, 1.5, 100)));

    MarketBarsDto dto = controller.bars(" aapl ", "1min", FROM, TO);

    assertThat(dto.symbol()).isEqualTo("AAPL");
    assertThat(dto.timeframe()).isEqualTo("1Min");
    assertThat(dto.source()).isEqualTo("ib");
    assertThat(dto.bars()).containsExactly(new MarketBarsDto.Bar("2026-12-07T14:00:00Z", 1, 2, 0.5, 1.5, 100));
  }

  @Test
  void subscriptionsNormaliseAndDeduplicateSymbols() {
    controller.replaceSubscriptions("1day", new MarketSubscriptionRequest(List.of(" brk.b", "BRK.B", "msft")));

    verify(feed).replaceSubscriptions(eq(BarSize.DAY1), eq(List.of("BRK.B", "MSFT")), any());
  }

  @Test
  void badSymbolsAndTimeframesAreRejectedBeforeIb() {
    assertThatThrownBy(() -> controller.bars("AAPL;DROP", "1Min", FROM, TO))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid symbol");
    assertThatThrownBy(() -> controller.replaceSubscriptions("1Hour", new MarketSubscriptionRequest(List.of("A"))))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("1Min or 1Day");
    assertThatThrownBy(() -> controller.replaceSubscriptions("1Min", new MarketSubscriptionRequest(List.of("A B"))))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid symbol");
    verifyNoInteractions(service, feed);
  }

  @Test
  void pricesSplitTrimAndDeduplicateSymbols() {
    when(feed.latestPrices(List.of("AAPL", "MSFT"))).thenReturn(Map.of("AAPL", 201.5));

    assertThat(controller.prices(" aapl, MSFT,,AAPL ").prices()).containsEntry("AAPL", 201.5);
    verify(feed).latestPrices(eq(List.of("AAPL", "MSFT")));
  }

  @Test
  void tooManyPriceSymbolsAreRejected() {
    String symbols = IntStream.range(0, 201).mapToObj(i -> "S" + i).collect(Collectors.joining(","));

    assertThatThrownBy(() -> controller.prices(symbols)).isInstanceOf(IllegalArgumentException.class);
    verify(feed, org.mockito.Mockito.never()).latestPrices(any());
  }
}
