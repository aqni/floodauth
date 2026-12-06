package io.github.aqni.floodauth.mixin;

import org.geysermc.floodgate.core.api.SimpleFloodgateApi;
import org.geysermc.floodgate.core.config.FloodgateConfig;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Read Floodgate's active naming and account-linking configuration. */
@Mixin(value = SimpleFloodgateApi.class, remap = false)
public interface FloodgateAccess {
  @Accessor("config")
  FloodgateConfig config();
}
