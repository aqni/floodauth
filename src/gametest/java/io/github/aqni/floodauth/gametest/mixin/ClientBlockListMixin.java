package io.github.aqni.floodauth.gametest.mixin;

import io.github.aqni.floodauth.gametest.OAuthFixture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Keep the native block-list loader, but serve its HTTP input from the local test fixture. */
@Mixin(targets = "com.mojang.patchy.MojangBlockListSupplier", remap = false)
abstract class ClientBlockListMixin {
  @ModifyArg(
      method = "createBlockList",
      at = @At(value = "INVOKE", target = "Ljava/net/URL;<init>(Ljava/lang/String;)V"),
      index = 0)
  private String localBlockList(String url) {
    String local = OAuthFixture.blockListUrl();
    return local == null ? url : local;
  }
}
