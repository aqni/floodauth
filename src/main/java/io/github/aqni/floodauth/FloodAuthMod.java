package io.github.aqni.floodauth;

import module java.base;

import io.github.aqni.floodauth.auth.LoginTicket;
import io.github.aqni.floodauth.auth.XboxAuthorization;
import net.fabricmc.api.DedicatedServerModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Server entrypoint and shared authentication services. Connections own their own state. */
public final class FloodAuthMod implements DedicatedServerModInitializer {
  public static final Logger LOGGER = LoggerFactory.getLogger("floodauth");

  private static FloodAuthMod instance;

  public static FloodAuthMod instance() {
    return instance;
  }

  private LoginTicket tickets;
  private XboxAuthorization authorizations;

  public XboxAuthorization authorizations() {
    return authorizations;
  }

  @Override
  public void onInitializeServer() {
    var settings = FloodAuthConfig.load();
    if (!settings.enabled()) return;

    try {
      tickets = new LoginTicket(settings.ticketLifetime());
    } catch (GeneralSecurityException error) {
      throw new IllegalStateException("Cannot initialize login signing key", error);
    }
    authorizations = new XboxAuthorization(settings.clientId().toString());
    instance = this;
    LOGGER.info(
        "Device Code authentication enabled; scope={}, automatic polling", XboxAuthorization.SCOPE);
  }

  public LoginTicket tickets() {
    return tickets;
  }
}
