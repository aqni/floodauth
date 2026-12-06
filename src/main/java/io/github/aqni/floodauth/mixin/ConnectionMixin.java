package io.github.aqni.floodauth.mixin;

import io.github.aqni.floodauth.protocol.ConnectionContext;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.*;

@Mixin(Connection.class)
abstract class ConnectionMixin implements ConnectionContext.Holder {
  @Unique private final ConnectionContext floodauth$context = new ConnectionContext();

  public ConnectionContext floodauth$context() {
    return floodauth$context;
  }
}
