package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import java.util.List;
import java.util.stream.Collectors;
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.geysermc.floodgate.api.FloodgateApi;

/** Inspects the live dedicated-server listeners without retaining disconnected players. */
final class ServerLoginProbe {
  private boolean lookupReturned;

  // Arm the only Login connection while the link fixture is holding its HTTP response.
  void watchLookup(MinecraftServer server) {
    var login =
        server.getConnection().getConnections().stream()
            .filter(Connection::isConnected)
            .map(Connection::getPacketListener)
            .filter(ServerLoginPacketListenerImpl.class::isInstance)
            .collect(com.google.common.collect.MoreCollectors.onlyElement());
    lookupReturned = false;
    ((PacketContextProvider) login)
        .getPacketContext()
        .set(
            TestServerBootstrap.AUTHENTICATOR_FINISHED,
            () -> server.execute(() -> lookupReturned = true));
  }

  LoginObservations.ServerState snapshot(
      MinecraftServer server, List<LoginObservations.Operation> operations, int loginQueries) {
    for (var player : server.getPlayerList().getPlayers()) {
      check(
          !FloodgateApi.getInstance().isFloodgatePlayer(player.getUUID()),
          "Java player was registered in Floodgate");
      check(
          player.getUUID().equals(player.getGameProfile().id()),
          "Server entity/Profile UUID mismatch");
    }
    return new LoginObservations.ServerState(
        List.copyOf(operations),
        loginQueries,
        server.getConnection().getConnections().stream().filter(Connection::isConnected).count(),
        server.getPlayerList().getPlayers().stream()
            .collect(Collectors.toMap(p -> p.getUUID(), p -> p.getGameProfile().name())),
        lookupReturned,
        server.isDedicatedServer(),
        server.usesAuthentication(),
        server.acceptsTransfers(),
        FabricLoader.getInstance().getEnvironmentType().name(),
        ProcessHandle.current().pid());
  }
}
