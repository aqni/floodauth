package io.github.aqni.floodauth.mixin;

import io.github.aqni.floodauth.profile.ProfileDiagnostics;
import io.github.aqni.floodauth.protocol.ConnectionContext;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerList.class)
abstract class PlayerJoinMixin {
  @Inject(method = "placeNewPlayer", at = @At("RETURN"))
  private void floodauth$joined(
      Connection connection, ServerPlayer player, CommonListenerCookie cookie, CallbackInfo ci) {
    if (ConnectionContext.of(connection).method == ConnectionContext.Method.RESTORE)
      ProfileDiagnostics.log("joined", player.getGameProfile());
  }
}
