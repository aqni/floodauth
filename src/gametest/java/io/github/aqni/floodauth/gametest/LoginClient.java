package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractStringWidget;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.dialog.DialogScreen;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.TransferState;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

final class LoginClient {
  private LoginClient() {}

  static void verifyDialogText(ClientGameTestContext context, String status) {
    context.waitForScreen(DialogScreen.class);
    context.runOnClient(c -> {
      var body = findBody(c.gui.screen());
      check(body != null, "Missing sign-in instructions");
      String text = body.getString();
      int code = text.indexOf("TEST1234");
      int url = text.indexOf("https://microsoft.com/devicelogin");
      check(
          code >= 0 && url > code && text.endsWith(status),
          "Unexpected sign-in instructions: " + text);
    });
  }

  static void verifyDialogActions(ClientGameTestContext context) {
    context.waitTicks(10);
    context.runOnClient(c -> {
      var original = c.gui.screen();
      var body = findBody(original);
      var link = findAction(body, ClickEvent.OpenUrl.class);
      check(
          link != null && link.uri().toString().equals("https://microsoft.com/devicelogin"),
          "Dialog did not contain the ordinary Microsoft verification link");
      c.options.chatLinksPrompt().set(true);
      ((DialogScreen<?>) original).runAction(Optional.of(link));
      check(
          c.gui.screen() instanceof ConfirmLinkScreen,
          "Link skipped the native confirmation screen");
      check(
          click(c.gui.screen(), CommonComponents.GUI_CANCEL.getString())
              || click(c.gui.screen(), CommonComponents.GUI_NO.getString()),
          "Missing link confirmation cancellation button");
      check(c.gui.screen() == original, "Link confirmation lost the authentication Dialog");
      var copy = findAction(body, ClickEvent.CopyToClipboard.class);
      check(
          copy != null && copy.value().equals("TEST1234"),
          "Dialog did not contain the device code copy action");
      String clipboard = c.keyboardHandler.getClipboard();
      try {
        ((DialogScreen<?>) original).runAction(Optional.of(copy));
        check(
            c.keyboardHandler.getClipboard().equals("TEST1234") && c.gui.screen() == original,
            "Native copy action failed or lost the authentication Dialog");
      } finally {
        c.keyboardHandler.setClipboard(clipboard);
      }
    });
  }

  static void connect(ClientGameTestContext context, TransferState state) {
    String address = "localhost:25566";
    context.runOnClient(c ->
        ConnectScreen.startConnecting(
            new TitleScreen(),
            c,
            ServerAddress.parseString(address),
            new ServerData("FloodAuth GameTest", address, ServerData.Type.OTHER),
            false,
            state));
  }

  static Map<net.minecraft.resources.Identifier, byte[]> handoff(byte[] ticket) {
    return Map.of(LoginObservations.METHOD, new byte[] {1}, LoginObservations.COOKIE, ticket);
  }

  static void completeAuthorization(ClientGameTestContext context) {
    waitForCheckInterval(context);
    clickDialog(context, "Continue");
  }

  static void waitForCheckInterval(ClientGameTestContext context) {
    long ready = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1100);
    context.waitFor(c -> System.nanoTime() - ready >= 0, 200);
  }

  static void waitForRejection(ClientGameTestContext context, String reason) {
    context.waitForScreen(DisconnectedScreen.class);
    context.runOnClient(c ->
        check(
            c.gui.screen().getNarrationMessage().getString().contains(reason),
            "Unexpected disconnect reason: " + c.gui.screen().getNarrationMessage().getString()));
  }

  static void clickDialog(ClientGameTestContext context, String label) {
    var original =
        context.computeOnClient(c -> {
          var screen = c.gui.screen();
          check(click(screen, label), "Missing Dialog button: " + label);
          return screen;
        });
    context.waitFor(c -> c.gui.screen() != original, 200);
  }

  private static <T extends ClickEvent> T findAction(Component message, Class<T> type) {
    for (Component part : message.getSiblings()) {
      var action = part.getStyle().getClickEvent();
      if (type.isInstance(action)) return type.cast(action);
    }
    return null;
  }

  private static Component findBody(GuiEventListener listener) {
    if (listener instanceof AbstractStringWidget text
        && findAction(text.getMessage(), ClickEvent.CopyToClipboard.class) != null)
      return text.getMessage();
    if (listener instanceof ContainerEventHandler container) {
      for (var child : container.children()) {
        var body = findBody(child);
        if (body != null) return body;
      }
    }
    return null;
  }

  static boolean click(GuiEventListener listener, String label) {
    if (listener instanceof AbstractButton button
        && button.getMessage().getString().equals(label)) {
      button.onPress(new MouseButtonInfo(0, 0));
      return true;
    }
    if (listener instanceof ContainerEventHandler container) {
      for (var child : container.children()) if (click(child, label)) return true;
    }
    return false;
  }

  static void disconnect(ClientGameTestContext context) {
    context.runOnClient(c -> {
      if (c.level != null) c.level.disconnect(Component.literal("GameTest finished"));
      c.disconnectWithProgressScreen(false);
    });
    context.waitTicks(2);
    context.setScreen(TitleScreen::new);
  }
}
