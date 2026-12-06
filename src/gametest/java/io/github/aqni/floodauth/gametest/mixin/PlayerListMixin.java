package io.github.aqni.floodauth.gametest.mixin;

import io.github.aqni.floodauth.gametest.TestServerBootstrap;
import java.net.SocketAddress;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PlayerList.class)
abstract class PlayerListMixin {
  @Inject(method = "canPlayerLogin", at = @At("HEAD"))
  private void admission(
      SocketAddress address, NameAndId name, CallbackInfoReturnable<Component> cir) {
    TestServerBootstrap.recordOperation("admission", name.id());
  }

  @Inject(method = "disconnectAllPlayersWithProfile", at = @At("HEAD"))
  private void eviction(UUID uuid, CallbackInfoReturnable<Boolean> cir) {
    TestServerBootstrap.recordOperation("eviction", uuid);
  }

  @Inject(method = "disconnectAllPlayersWithProfile", at = @At("RETURN"))
  private void evicted(UUID uuid, CallbackInfoReturnable<Boolean> cir) {
    if (cir.getReturnValue()) TestServerBootstrap.recordOperation("evicted", uuid);
  }

  @Inject(method = "loadPlayerData", at = @At("HEAD"))
  private void data(NameAndId name, CallbackInfoReturnable<Optional<CompoundTag>> cir) {
    TestServerBootstrap.recordOperation("data", name.id());
  }
}
