package io.github.aqni.floodauth.mixin;

import net.minecraft.server.network.ConfigurationTask;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ServerConfigurationPacketListenerImpl.class)
public interface ConfigurationAccess {
  @Accessor("currentTask")
  ConfigurationTask floodauth$currentTask();
}
