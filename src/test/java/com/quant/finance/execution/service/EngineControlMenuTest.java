package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.quant.finance.execution.command.CommandDispatcher;
import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.dto.CommandResult;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.enums.BotCommand;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.telegram.telegrambots.meta.api.methods.commands.GetMyCommands;
import org.telegram.telegrambots.meta.api.methods.commands.SetMyCommands;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.generics.TelegramClient;

class EngineControlMenuTest {

  private final TelegramClient telegram = mock(TelegramClient.class);
  private final CommandDispatcher dispatcher = mock(CommandDispatcher.class);
  private final ApplicationProperties properties = new ApplicationProperties();
  private final EngineControlMenu menu = new EngineControlMenu(telegram, dispatcher, properties);

  @Test
  void anActionAsksFirstAndRunsNothing() throws Exception {
    menu.onCallback(press(EngineControlMenu.ASK + "RESTART", Instant.now()), "telegram:1");

    EditMessageText edit = lastEdit();
    assertThat(edit.getText()).contains("Restart ExecutionEngine?");
    assertThat(edit.getReplyMarkup().getKeyboard().get(0).get(0).getCallbackData())
        .startsWith(EngineControlMenu.OK + "RESTART:");
    assertThat(edit.getReplyMarkup().getKeyboard().get(0).get(1).getCallbackData()).isEqualTo(EngineControlMenu.MENU);
    verify(dispatcher, never()).dispatch(any());
  }

  @Test
  void confirmRunsTheCommandAndShowsTheAnswer() throws Exception {
    when(dispatcher.dispatch(any())).thenReturn(CommandResult.accepted("Deploying <main>", "t1"));

    menu.onCallback(press(EngineControlMenu.OK + "DEPLOY:" + Instant.now().getEpochSecond(), Instant.now()),
        "telegram:1");

    ArgumentCaptor<TradeCommandDto> sent = ArgumentCaptor.forClass(TradeCommandDto.class);
    verify(dispatcher).dispatch(sent.capture());
    assertThat(sent.getValue().getCommand()).isEqualTo(BotCommand.DEPLOY_ENGINE);
    assertThat(sent.getValue().getRequestedBy()).isEqualTo("telegram:1");
    EditMessageText edit = lastEdit();
    assertThat(edit.getText()).isEqualTo("🚀 Deploying &lt;main&gt;");
    assertThat(edit.getReplyMarkup().getKeyboard().get(0))
        .extracting(b -> b.getCallbackData())
        .containsExactly(EngineControlMenu.MENU, TelegramMenu.HOME);
  }

  @Test
  void anOldQuestionRunsNothing() throws Exception {
    long askedAt = Instant.now().minus(EngineControlMenu.TTL).minusSeconds(5).getEpochSecond();

    menu.onCallback(press(EngineControlMenu.OK + "STOP:" + askedAt, Instant.now()), "telegram:1");

    verify(dispatcher, never()).dispatch(any());
    assertThat(lastEdit().getText()).contains("expired");
  }

  @Test
  void anOldMenuMessageStillWorks() throws Exception {
    when(dispatcher.dispatch(any())).thenReturn(CommandResult.accepted("Restarting", "t1"));
    Instant yesterday = Instant.now().minusSeconds(86_400);

    menu.onCallback(press(EngineControlMenu.OK + "RESTART:" + Instant.now().getEpochSecond(), yesterday),
        "telegram:1");

    verify(dispatcher).dispatch(any());
  }

  @Test
  void theEngineMenuLinksBackToTheMainMenu() {
    assertThat(EngineControlMenu.menuButtons().getKeyboard())
        .flatExtracting(row -> row.stream().map(b -> b.getCallbackData()).toList())
        .contains(TelegramMenu.HOME);
  }

  @Test
  void cancelGoesBackToTheMenu() throws Exception {
    menu.onCallback(press(EngineControlMenu.MENU, Instant.now().minus(EngineControlMenu.TTL.multipliedBy(2))),
        "telegram:1");

    assertThat(lastEdit().getText()).isEqualTo(EngineControlMenu.menuText());
    verify(dispatcher, never()).dispatch(any());
  }

  @Test
  void addsStartMenuAndControlToTheCommandMenuAndKeepsTheRest() throws Exception {
    properties.getClient().getTelegram().setEnabled(true);
    when(telegram.execute(any(GetMyCommands.class)))
        .thenReturn(new ArrayList<>(List.of(new org.telegram.telegrambots.meta.api.objects.commands.BotCommand("positions", "Open positions"))));

    menu.registerCommand();

    ArgumentCaptor<SetMyCommands> set = ArgumentCaptor.forClass(SetMyCommands.class);
    verify(telegram).execute(set.capture());
    assertThat(set.getValue().getCommands()).extracting(org.telegram.telegrambots.meta.api.objects.commands.BotCommand::getCommand).containsExactly("start", "menu", "positions", "control", "streams");
  }

  @Test
  void movesStartAndMenuToTheTopKeepingTheirDescriptions() throws Exception {
    properties.getClient().getTelegram().setEnabled(true);
    when(telegram.execute(any(GetMyCommands.class)))
        .thenReturn(new ArrayList<>(List.of(
            new org.telegram.telegrambots.meta.api.objects.commands.BotCommand("positions", "Open positions"),
            new org.telegram.telegrambots.meta.api.objects.commands.BotCommand("control", "Buttons"),
            new org.telegram.telegrambots.meta.api.objects.commands.BotCommand("menu", "My menu"),
            new org.telegram.telegrambots.meta.api.objects.commands.BotCommand("streams", "Streams"),
            new org.telegram.telegrambots.meta.api.objects.commands.BotCommand("start", "My start"))));

    menu.registerCommand();

    ArgumentCaptor<SetMyCommands> set = ArgumentCaptor.forClass(SetMyCommands.class);
    verify(telegram).execute(set.capture());
    assertThat(set.getValue().getCommands())
        .extracting(org.telegram.telegrambots.meta.api.objects.commands.BotCommand::getCommand)
        .containsExactly("start", "menu", "positions", "control", "streams");
    assertThat(set.getValue().getCommands().get(0).getDescription()).isEqualTo("My start");
    assertThat(set.getValue().getCommands().get(1).getDescription()).isEqualTo("My menu");
  }

  @Test
  void leavesTheMenuAloneWhenAllAreAlreadyThere() throws Exception {
    properties.getClient().getTelegram().setEnabled(true);
    when(telegram.execute(any(GetMyCommands.class)))
        .thenReturn(new ArrayList<>(List.of(
            new org.telegram.telegrambots.meta.api.objects.commands.BotCommand("start", "Start"),
            new org.telegram.telegrambots.meta.api.objects.commands.BotCommand("menu", "Menu"),
            new org.telegram.telegrambots.meta.api.objects.commands.BotCommand("control", "Buttons"),
            new org.telegram.telegrambots.meta.api.objects.commands.BotCommand("streams", "Streams"))));

    menu.registerCommand();

    verify(telegram, never()).execute(any(SetMyCommands.class));
  }

  private EditMessageText lastEdit() throws Exception {
    ArgumentCaptor<EditMessageText> edit = ArgumentCaptor.forClass(EditMessageText.class);
    verify(telegram, org.mockito.Mockito.atLeastOnce()).execute(edit.capture());
    return edit.getValue();
  }

  private static CallbackQuery press(String data, Instant sent) {
    Message message = new Message();
    message.setChat(new Chat(-100L, "group"));
    message.setMessageId(7);
    message.setDate((int) sent.getEpochSecond());
    CallbackQuery callback = new CallbackQuery();
    callback.setId("cb1");
    callback.setData(data);
    callback.setMessage(message);
    return callback;
  }
}
