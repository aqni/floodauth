package io.github.aqni.floodauth.mixin;

import org.geysermc.floodgate.core.api.SimpleFloodgateApi;
import org.geysermc.floodgate.core.config.FloodgateConfig;
import org.geysermc.floodgate.core.util.HttpClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Read the installed naming configuration and HTTP client; no login or player mutation. */
@Mixin(value = SimpleFloodgateApi.class, remap = false)
public interface FloodgateAccess {
  @Accessor("config")
  FloodgateConfig config();

  @Accessor("httpClient")
  HttpClient httpClient();
}
