# FloodAuth

[![Ask DeepWiki](https://deepwiki.com/badge.svg)](https://deepwiki.com/aqni/floodauth)

A server-side Fabric mod for Java session authentication and Xbox sign-in through the same Minecraft server address. No client mod is required.

## Installation

1. Set up a Minecraft Java Edition server with Fabric Loader.
2. Place FloodAuth and Floodgate in the server's `mods/` directory. Install Fabric API as required by Floodgate.
3. Set `accepts-transfers=true` in `server.properties`, then restart the server.

FloodAuth creates `config/floodauth.properties` on first startup. The bundled Microsoft application ID is ready to use; restart the server after changing settings.

## Signing in

| Server mode | Player identity | Authentication |
| --- | --- | --- |
| Online | Name and UUID match a Java account | Java session authentication |
| Online | Other identities | Xbox sign-in |
| Offline | All players | Xbox sign-in |

1. Copy the sign-in code shown in the game.
2. Open the displayed Microsoft URL and enter the code to sign in.
3. Return to the game. You will join the server automatically once sign-in completes.

If the code dialog stays open after sign-in is cancelled, declined or expires, press Esc to see the disconnect reason.

FloodAuth requests the `XboxLive.signin` permission to verify your Xbox ID (XUID) and read your gamertag. It does not request offline access or store Microsoft or Xbox access tokens.

## Floodgate integration

- Xbox identities follow Floodgate's UUID and naming rules.
- Account linking follows Floodgate settings: linked Java identities are used when enabled, and required links are enforced.
- Mods relying on Floodgate player detection may not recognize Xbox logins.
