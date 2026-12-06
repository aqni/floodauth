package io.github.aqni.floodauth.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.aqni.floodauth.protocol.AuthorizationTask;
import java.util.Optional;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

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
}
