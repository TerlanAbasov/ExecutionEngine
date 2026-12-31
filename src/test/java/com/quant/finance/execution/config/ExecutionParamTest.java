package com.quant.finance.execution.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ExecutionParamTest {

  @Test
  void durationsAreWrittenTheShortWayAndCheckedAgainstTheirRange() {
    assertThat(ExecutionParam.STOP_TRAILER_CHECK_INTERVAL.normalize(" 15 s")).isEqualTo("15s");
    assertThat(ExecutionParam.STOP_TRAILER_CHECK_INTERVAL.normalize("PT1M")).isEqualTo("1m");
    assertThat(ExecutionParam.ALERTS_PROCESS_INTERVAL.normalize("1500ms")).isEqualTo("1500ms");
    assertThat(ExecutionParam.IB_ERROR_NOTIFY_COOLDOWN.normalize("0s")).isEqualTo("0s");

    assertThatThrownBy(() -> ExecutionParam.STOP_TRAILER_CHECK_INTERVAL.normalize("1s"))
        .hasMessage("stopTrailer.checkInterval must be from 5s to 5m, not 1s");
    assertThatThrownBy(() -> ExecutionParam.END_OF_DAY_CLOSE_CHECK_INTERVAL.normalize("1m"))
        .hasMessageContaining("from 5s to 30s");
    assertThatThrownBy(() -> ExecutionParam.POSITIONS_SYNC_INTERVAL.normalize("soon"))
        .hasMessageContaining("must be a duration such as 500ms, 15s, 10m or 1h");
  }

  @Test
  void switchesAndChatIdsAreChecked() {
    assertThat(ExecutionParam.TELEGRAM_ENABLED.normalize("TRUE")).isEqualTo("true");
    assertThatThrownBy(() -> ExecutionParam.TELEGRAM_ENABLED.normalize("yes")).hasMessageContaining("true or false");
    assertThat(ExecutionParam.TELEGRAM_CHAT_ID.normalize("-1001234567890")).isEqualTo("-1001234567890");
    assertThat(ExecutionParam.TELEGRAM_CHAT_ID.normalize("@quant_alerts")).isEqualTo("@quant_alerts");
    assertThatThrownBy(() -> ExecutionParam.TELEGRAM_CHAT_ID.normalize("my chat")).hasMessageContaining("chat id");
  }

  @Test
  void oldPropertiesInMillisecondsOrSecondsBecomeDurations() {
    assertThat(ExecutionParam.POSITIONS_SYNC_INTERVAL.fromLegacy("600000")).isEqualTo("10m");
    assertThat(ExecutionParam.IB_CONTRACT_DETAILS_TIMEOUT.fromLegacy("60")).isEqualTo("1m");
    assertThat(ExecutionParam.ALERTS_PROCESS_INTERVAL.fromLegacy("1000")).isEqualTo("1s");
    assertThat(ExecutionParam.TELEGRAM_ENABLED.fromLegacy(" true ")).isEqualTo("true");
  }

  @Test
  void everyDefaultIsValidAndEveryKeyIsUnique() {
    for (ExecutionParam p : ExecutionParam.values()) {
      if (!p.defaultValue().isEmpty()) {
        assertThat(p.normalize(p.defaultValue())).as(p.key()).isEqualTo(p.defaultValue());
      }
      assertThat(ExecutionParam.byKey(p.key())).hasValue(p);
    }
  }
}
