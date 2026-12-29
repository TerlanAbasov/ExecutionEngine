package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.quant.finance.execution.config.ApplicationProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.telegram.telegrambots.meta.api.methods.ParseMode;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.generics.TelegramClient;

class NotificationServiceTest {

  private final TelegramClient telegram = mock(TelegramClient.class);
  private NotificationService notifications;

  @BeforeEach
  void setUp() {
    ApplicationProperties properties = new ApplicationProperties();
    properties.getClient().getTelegram().setEnabled(true);
    properties.getClient().getTelegram().setChatId("42");
    notifications = new NotificationService(telegram, properties);
  }

  private SendMessage sent() throws Exception {
    ArgumentCaptor<SendMessage> captor = ArgumentCaptor.forClass(SendMessage.class);
    verify(telegram).execute(captor.capture());
    return captor.getValue();
  }

  @Test
  void aPlainMessageIsSentAsItIsWithoutParsing() throws Exception {
    notifications.notify("❌ Strategy 'kalman_trend' not found");

    SendMessage message = sent();
    assertThat(message.getText()).isEqualTo("❌ Strategy 'kalman_trend' not found");
    assertThat(message.getParseMode()).isNull();
  }

  @Test
  void anHtmlMessageIsParsedAsHtml() throws Exception {
    notifications.notifyHtml("<b>Deploy failed</b>: " + NotificationService.escapeHtml("a<b & c>"));

    SendMessage message = sent();
    assertThat(message.getText()).isEqualTo("<b>Deploy failed</b>: a&lt;b &amp; c&gt;");
    assertThat(message.getParseMode()).isEqualTo(ParseMode.HTML);
  }

  @Test
  void aTelegramFailureIsLoggedNotThrown() throws Exception {
    when(telegram.execute(any(SendMessage.class))).thenThrow(new RuntimeException("down"));

    notifications.notify("hello");
  }
}
