package com.quant.finance.execution.command;

import static org.assertj.core.api.Assertions.assertThat;

import com.quant.finance.execution.enums.BotCommand;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Commands are recognised whatever the host's locale (az/tr lowercase "I" to a dotless "ı"). */
class CommandParserTest {

  private final CommandParser parser = new CommandParser();
  private Locale original;

  @BeforeEach
  void azerbaijaniHost() {
    original = Locale.getDefault();
    Locale.setDefault(Locale.forLanguageTag("az-AZ"));
  }

  @AfterEach
  void restore() {
    Locale.setDefault(original);
  }

  @Test
  void upperCaseCommandsWithAnIAreRecognised() {
    assertThat(parser.parse("/CLOSEALL", 1L).getCommand()).isEqualTo(BotCommand.CLOSE_ALL);
    assertThat(parser.parse("/OPENORDERS", 1L).getCommand()).isEqualTo(BotCommand.OPEN_ORDERS);
    assertThat(parser.parse("/PNLSINGLE 123", 1L).getCommand()).isEqualTo(BotCommand.PNL_SINGLE);
  }

  @Test
  void lowerCaseCommandsStillWork() {
    assertThat(parser.parse("/positions", 1L).getCommand()).isEqualTo(BotCommand.POSITIONS);
  }
}
