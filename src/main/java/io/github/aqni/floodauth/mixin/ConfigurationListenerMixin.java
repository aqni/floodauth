package io.github.aqni.floodauth.mixin;

import io.github.aqni.floodauth.protocol.AuthorizationTask;
import java.util.Queue;
import net.minecraft.server.network.ConfigurationTask;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerConfigurationPacketListenerImpl.class)
abstract class ConfigurationListenerMixin implements AuthorizationTask.Owner {
  @Shadow @Final private Queue<ConfigurationTask> configurationTasks;
  @Shadow private ConfigurationTask currentTask;

  @Shadow
  protected abstract void startNextTask();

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
