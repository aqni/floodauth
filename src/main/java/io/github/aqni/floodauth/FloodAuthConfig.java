package io.github.aqni.floodauth;

import module java.base;

import net.fabricmc.loader.api.FabricLoader;

/**
 * Immutable settings mapped from UTF-8 properties; defaults and user-facing comments live in
 * resources.
 */
public record FloodAuthConfig(boolean enabled, UUID clientId, Duration ticketLifetime) {
  public static final String FILE_NAME = "floodauth.properties";

  public FloodAuthConfig {
    if (ticketLifetime == null || ticketLifetime.toMillis() < 1) {
      throw new IllegalArgumentException("ticketLifetime must be at least 1 millisecond");
    }
    if (enabled && clientId == null) {
      throw new IllegalArgumentException("clientId is required when enabled=true");
    }
  }

  public static FloodAuthConfig load() {
    return load(FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME));
  }

  static FloodAuthConfig load(Path file) {
    try {
      var values = loadProperties(file);
      values.replaceAll((key, value) -> ((String) value).strip());
      boolean enabled = Boolean.parseBoolean(values.getProperty("enabled"));
      String clientId = values.getProperty("clientId");
      return new FloodAuthConfig(
          enabled,
          clientId.isEmpty() ? null : UUID.fromString(clientId),
          Duration.parse(values.getProperty("ticketLifetime")));
    } catch (IOException error) {
      throw new UncheckedIOException("Cannot load configuration: " + file, error);
    } catch (IllegalArgumentException | DateTimeException | ArithmeticException error) {
      throw new IllegalArgumentException(
          "Invalid configuration in " + file + ": " + error.getMessage(), error);
    }
  }

  private static Properties loadProperties(Path file) throws IOException {
    byte[] defaults;
    try (var input = FloodAuthConfig.class.getResourceAsStream("/" + FILE_NAME)) {
      if (input == null) {
        throw new IllegalStateException("Missing bundled configuration resource: /" + FILE_NAME);
      }
      defaults = input.readAllBytes();
    }

    var values = new Properties();
    values.load(new StringReader(new String(defaults, StandardCharsets.UTF_8)));
    if (Files.exists(file)) {
      try (var reader = Files.newBufferedReader(file)) {
        values.load(reader);
      }
    } else {
      Files.createDirectories(file.toAbsolutePath().getParent());
      Files.write(file, defaults, StandardOpenOption.CREATE_NEW);
    }
    return values;
  }
}
