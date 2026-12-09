package io.github.aqni.floodauth.mixin;

import io.github.aqni.floodauth.protocol.AuthorizationTask;
import java.util.Queue;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.common.ServerboundCustomClickActionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ConfigurationTask;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerConfigurationPacketListenerImpl.class)
abstract class ConfigurationListenerMixin extends ServerCommonPacketListenerImpl
    implements AuthorizationTask.Owner {
  @Shadow @Final private Queue<ConfigurationTask> configurationTasks;
  @Shadow private ConfigurationTask currentTask;

  @Shadow
  protected abstract void startNextTask();

  protected ConfigurationListenerMixin(
      MinecraftServer server, Connection connection, CommonListenerCookie cookie) {
    super(server, connection, cookie);
  }

  @Override
  public void handleCustomClickAction(ServerboundCustomClickActionPacket packet) {
    PacketUtils.ensureRunningOnSameThread(packet, this, server.packetProcessor());
    var task = floodauth$authorizationTask();
    if (task == null) super.handleCustomClickAction(packet);
    else task.handleAction(packet.id(), packet.payload().isPresent());
  }

  @Override
  public void floodauth$startAuthorization(AuthorizationTask task) {
    configurationTasks.add(task);
    startNextTask();
  }

  @Override
  public AuthorizationTask floodauth$authorizationTask() {
    return currentTask instanceof AuthorizationTask task ? task : null;
  }

  @Inject(method = "onDisconnect", at = @At("HEAD"))
  private void floodauth$close(CallbackInfo ci) {
    var task = floodauth$authorizationTask();
    if (task != null) task.close();
  }
}
