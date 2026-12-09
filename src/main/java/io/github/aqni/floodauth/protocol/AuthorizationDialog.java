package io.github.aqni.floodauth.protocol;

import module java.base;

import io.github.aqni.floodauth.auth.XboxAuthorization;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.dialog.ActionButton;
import net.minecraft.server.dialog.CommonButtonData;
import net.minecraft.server.dialog.CommonDialogData;
import net.minecraft.server.dialog.DialogAction;
import net.minecraft.server.dialog.NoticeDialog;
import net.minecraft.server.dialog.action.StaticAction;
import net.minecraft.server.dialog.body.PlainMessage;

/** Builds authentication dialogs without sending packets or changing session state. */
final class AuthorizationDialog {
  private AuthorizationDialog() {}

  static NoticeDialog create(XboxAuthorization.Prompt prompt, Identifier cancelAction) {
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
            .append("\n\nEnter the code online. You will join automatically after signing in.");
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
    var cancel =
        new ActionButton(
            new CommonButtonData(Component.literal("Cancel"), Optional.empty(), 100),
            Optional.of(new StaticAction(new ClickEvent.Custom(cancelAction, Optional.empty()))));
    return new NoticeDialog(common, cancel);
  }
}
