package io.github.aqni.floodauth.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.aqni.floodauth.protocol.AuthorizationTask;
import java.util.Optional;
import net.minecraft.nbt.Tag;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Native common packets that have no Fabric event; task scheduling stays with Configuration. */
@Mixin(ServerCommonPacketListenerImpl.class)
abstract class AuthorizationMixin {
  @WrapOperation(
      method = "handleCustomClickAction",
      at =
          @At(
              value = "INVOKE",
              target =
                  "Lnet/minecraft/server/MinecraftServer;handleCustomClickAction(Lnet/minecraft/resources/Identifier;Ljava/util/Optional;)V"))
  private void floodauth$action(
      MinecraftServer owner, Identifier action, Optional<Tag> payload, Operation<Void> original) {
    var task = AuthorizationTask.get((ServerCommonPacketListenerImpl) (Object) this);
    if (task == null) original.call(owner, action, payload);
    else task.handleAction(action, payload.isPresent());
  }

  @Inject(method = "handlePong", at = @At("HEAD"), cancellable = true)
  private void floodauth$pong(ServerboundPongPacket packet, CallbackInfo ci) {
    var task = AuthorizationTask.get((ServerCommonPacketListenerImpl) (Object) this);
    if (task != null && task.handlePong(packet)) ci.cancel();
  }

  @WrapMethod(method = "disconnect(Lnet/minecraft/network/DisconnectionDetails;)V")
  private void floodauth$disconnect(DisconnectionDetails details, Operation<Void> original) {
    var listener = (ServerCommonPacketListenerImpl) (Object) this;
    var task = AuthorizationTask.get(listener);
    if (task == null || !task.disconnect(details)) original.call(details);
  }
}
