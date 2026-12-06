package io.github.aqni.floodauth.protocol;

import module java.base;

import io.github.aqni.floodauth.auth.XboxAuthorization;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.dialog.ActionButton;
import net.minecraft.server.dialog.CommonButtonData;
import net.minecraft.server.dialog.CommonDialogData;
import net.minecraft.server.dialog.ConfirmationDialog;
import net.minecraft.server.dialog.DialogAction;
import net.minecraft.server.dialog.action.StaticAction;
import net.minecraft.server.dialog.body.PlainMessage;

/** Builds authentication dialogs without sending packets or changing session state. */
final class AuthorizationDialog {
  static final String INSTRUCTIONS = "Enter the code online, then continue.";

  static String status(XboxAuthorization.Pending reason) {
    return switch (reason) {
      case COOLDOWN -> "Try again in a moment.";
      case RETRY -> "Service unavailable. Try again later.";
      case WAITING -> "Finish signing in, then try again.";
    };
  }

  private AuthorizationDialog() {}

  static ConfirmationDialog create(
      XboxAuthorization.Prompt prompt,
      String status,
      Identifier checkAction,
      Identifier cancelAction) {
    var message =
        Component.empty()
            .append(
                Component.literal("Code: " + prompt.userCode() + "  (click to copy)")
                    .withStyle(style ->
                        style
                            .withBold(true)
                            .withClickEvent(new ClickEvent.CopyToClipboard(prompt.userCode()))))
            .append("\n")
            .append(
                Component.literal(prompt.verificationUri().toString())
                    .withStyle(style ->
                        style
                            .withUnderlined(true)
                            .withColor(0x55FFFF)
                            .withClickEvent(new ClickEvent.OpenUrl(prompt.verificationUri()))))
            .append("\n\n" + status);
    var common =
        new CommonDialogData(
            Component.literal("Sign in with Xbox"),
            Optional.empty(),
            true,
            false,
            // Keep the dialog open when the player copies the code or follows the link.
            DialogAction.NONE,
            List.of(new PlainMessage(message, PlainMessage.DEFAULT_WIDTH)),
            List.of());
    return new ConfirmationDialog(
        common,
        button(
            "Continue",
            Optional.of(Component.literal("Verify your Xbox ID and gamertag.")),
            checkAction),
        button("Cancel", Optional.empty(), cancelAction));
  }

  private static ActionButton button(String label, Optional<Component> tooltip, Identifier id) {
    return new ActionButton(
        new CommonButtonData(Component.literal(label), tooltip, 100),
        Optional.of(new StaticAction(new ClickEvent.Custom(id, Optional.empty()))));
  }
}
