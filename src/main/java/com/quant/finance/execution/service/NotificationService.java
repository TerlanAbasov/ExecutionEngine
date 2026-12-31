package com.quant.finance.execution.service;

import com.quant.finance.execution.dto.TVAlertDto;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.methods.ParseMode;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;
import tools.jackson.databind.ObjectMapper;

@Service
@Slf4j
@RequiredArgsConstructor
public class NotificationService {
  private final TelegramClient telegramClient;
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final AppParamService params;

  public void notify(TVAlertDto alert) {
    try {
      if (params.bool(com.quant.finance.execution.config.ExecutionParam.TELEGRAM_ENABLED)) {
        String message = convertToJson(alert);
        logMessage(message);

        send(message, null);
      }
    } catch (Exception e) {
      log.error(e.getMessage(), e);
    }
  }

  /**
   * Sends {@code message} as plain text: symbols, strategy names and IB or exception messages are passed in as they
   * are, and Telegram would refuse Markdown that one of them breaks (an underscore in {@code kalman_trend}).
   */
  public void notify(String message) {
    sendSafely(message, null);
  }

  /** Sends {@code html} with Telegram's HTML formatting; put every value in it through {@link #escapeHtml}. */
  public void notifyHtml(String html) {
    sendSafely(html, ParseMode.HTML);
  }

  /** {@code text} made safe to put inside a {@link #notifyHtml} message. */
  public static String escapeHtml(String text) {
    return text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  private void sendSafely(String text, String parseMode) {
    try {
      if (params.bool(com.quant.finance.execution.config.ExecutionParam.TELEGRAM_ENABLED)) {
        logMessage(text);
        send(text, parseMode);
      }
    } catch (Exception e) {
      log.error(e.getMessage(), e);
    }
  }

  private void send(String text, String parseMode) throws TelegramApiException {
    telegramClient.execute(SendMessage.builder()
        .chatId(params.string(com.quant.finance.execution.config.ExecutionParam.TELEGRAM_CHAT_ID))
        .text(text)
        .parseMode(parseMode)
        .build());
  }

  public String convertToJson(TVAlertDto model) {
    ObjectMapper objectMapper = new ObjectMapper();
    return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(model);
  }

  private void logMessage(String message) {
    log.debug("Sending notification={}", message);
  }

  @PreDestroy
  public void onShutdown() {
    notify("\uD83D\uDED1 Shutting down ExecutionEngine!");
  }
}

