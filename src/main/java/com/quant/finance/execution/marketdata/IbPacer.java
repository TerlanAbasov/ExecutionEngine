package com.quant.finance.execution.marketdata;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Lets at most {@code max} historical requests start in any {@code window}; callers past that wait their turn.
 * Callers are served one at a time, so they also start in order.
 */
final class IbPacer {

  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  private final int max;
  private final Duration window;
  private final Clock clock;
  private final Sleeper sleeper;
  private final Deque<Instant> started = new ArrayDeque<>();

  IbPacer(int max, Duration window, Clock clock, Sleeper sleeper) {
    this.max = Math.max(1, max);
    this.window = window;
    this.clock = clock;
    this.sleeper = sleeper;
  }

  synchronized void acquire() throws InterruptedException {
    while (true) {
      Instant now = clock.instant();
      Instant windowStart = now.minus(window);
      while (!started.isEmpty() && !started.peekFirst().isAfter(windowStart)) {
        started.pollFirst();
      }
      if (started.size() < max) {
        started.addLast(now);
        return;
      }
      long waitMillis = Duration.between(windowStart, started.peekFirst()).toMillis() + 1;
      sleeper.sleep(Math.max(1, waitMillis));
    }
  }
}
