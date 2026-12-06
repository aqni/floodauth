package io.github.aqni.floodauth.mixin;

import org.geysermc.floodgate.mod.FloodgateMod;
import org.geysermc.floodgate.shadow.google.inject.Injector;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Access Floodgate's initialized services, including its loaded translations. */
@Mixin(value = FloodgateMod.class, remap = false)
public interface FloodgateModAccess {
  @Accessor("injector")
  Injector injector();
}
