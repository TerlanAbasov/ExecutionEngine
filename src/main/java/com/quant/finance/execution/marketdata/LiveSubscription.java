package com.quant.finance.execution.marketdata;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

/**
 * One symbol's IB keepUpToDate bar stream: the bars IB sent first, then every update (the forming bar is replaced
 * until a newer one starts). Older history merged in by backfills.
 */
final class LiveSubscription {

  final String symbol;
  final BarSize size;
  final int requestId;
  /** Completes when IB has sent the initial bars (historicalDataEnd), or fails with the request's error. */
  final CompletableFuture<Void> ready = new CompletableFuture<>();

  private final TreeMap<Instant, MarketBar> bars = new TreeMap<>();
  /** Bars from here on are held (streamed or backfilled). */
  private Instant coveredFrom;
  /** The longest lookback anyone asked for; older bars are dropped. */
  private Duration lookback = Duration.ZERO;
  private volatile Instant lastRead;
  private volatile boolean broken;

  LiveSubscription(String symbol, BarSize size, int requestId, Instant coveredFrom, Instant now) {
    this.symbol = symbol;
    this.size = size;
    this.requestId = requestId;
    this.coveredFrom = coveredFrom;
    this.lastRead = now;
  }

  synchronized void put(MarketBar bar) {
    bars.put(bar.time(), bar);
  }

  synchronized void putAll(Collection<MarketBar> backfill) {
    for (MarketBar bar : backfill) {
      bars.putIfAbsent(bar.time(), bar); // streamed bars are newer information than a backfill of the same minute
    }
  }

  synchronized Instant coveredFrom() {
    return coveredFrom;
  }

  synchronized void coveredFrom(Instant from) {
    if (from.isBefore(coveredFrom)) {
      coveredFrom = from;
    }
  }

  /** The bars from {@code from} on, oldest first; also trims what no reader needs any more. */
  synchronized List<MarketBar> read(Instant from, Duration requested, Instant now) {
    lastRead = now;
    if (requested.compareTo(lookback) > 0) {
      lookback = requested;
    }
    Instant keepFrom = now.minus(lookback);
    bars.headMap(keepFrom).clear();
    if (coveredFrom.isBefore(keepFrom)) {
      coveredFrom = keepFrom;
    }
    return new ArrayList<>(bars.tailMap(from, true).values());
  }

  Instant lastRead() {
    return lastRead;
  }

  /** IB reported an error after the stream had started: the next reader opens a new one. */
  void markBroken() {
    broken = true;
  }

  boolean isBroken() {
    return broken || ready.isCompletedExceptionally();
  }
}
