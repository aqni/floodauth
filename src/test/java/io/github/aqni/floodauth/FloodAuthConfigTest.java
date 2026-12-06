package io.github.aqni.floodauth;

import static io.github.aqni.floodauth.FloodAuthConfig.FILE_NAME;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FloodAuthConfigTest {
  @TempDir Path directory;

  @Test
  void copiesTheCommentedResourceVerbatimAndLoadsItsDefaults() throws Exception {
    var file = directory.resolve("config").resolve(FILE_NAME);
    var defaults = FloodAuthConfig.load(file);
    try (var input = FloodAuthConfig.class.getResourceAsStream("/" + FILE_NAME)) {
      assertNotNull(input);
      assertArrayEquals(input.readAllBytes(), Files.readAllBytes(file));
    }
    var config = new Properties();
    try (var reader = Files.newBufferedReader(file)) {
      config.load(reader);
    }
    var fields =
        Arrays.stream(FloodAuthConfig.class.getRecordComponents())
            .map(component -> component.getName())
            .collect(Collectors.toSet());
    assertEquals(fields, config.stringPropertyNames());
    assertTrue(defaults.enabled());
    assertEquals(UUID.fromString("f09c6068-7cff-4679-9338-bc62b658ecc0"), defaults.clientId());
    assertEquals(defaults.clientId().toString(), config.getProperty("clientId"));
    assertEquals(Duration.ofSeconds(30), defaults.ticketLifetime());
    assertEquals(defaults, FloodAuthConfig.load(file));
  }

  @Test
  void partialPropertiesOverrideDefaultsWithoutRewritingComments() throws Exception {
    var file = directory.resolve(FILE_NAME);
    var input =
        """
        # User settings and comments stay untouched.
        enabled=false
        clientId=12345678-1234-4234-8234-123456789abc
        ticketLifetime=PT15S
        """;
    Files.writeString(file, input);
    var settings = FloodAuthConfig.load(file);
    assertFalse(settings.enabled());
    assertEquals(UUID.fromString("12345678-1234-4234-8234-123456789abc"), settings.clientId());
    assertEquals(Duration.ofSeconds(15), settings.ticketLifetime());
    assertEquals(input, Files.readString(file));
  }

  @Test
  void emptyFilesUseDefaultsAndExplicitBlankIdsDoNotFallBack() throws Exception {
    var file = directory.resolve(FILE_NAME);
    Files.writeString(file, "");
    var config = FloodAuthConfig.load(file);
    assertTrue(config.enabled());
    assertEquals(UUID.fromString("f09c6068-7cff-4679-9338-bc62b658ecc0"), config.clientId());
    assertEquals(Duration.ofSeconds(30), config.ticketLifetime());
    assertEquals("", Files.readString(file));
    Files.writeString(file, "clientId=\n");
    assertThrows(IllegalArgumentException.class, () -> FloodAuthConfig.load(file));
    Files.writeString(file, "enabled=false\nclientId=\n");
    assertFalse(FloodAuthConfig.load(file).enabled());
    assertNull(FloodAuthConfig.load(file).clientId());
  }

  @Test
  void aSingleOverrideKeepsOtherDefaultsAndWhitespaceIsTrimmed() throws Exception {
    var file = directory.resolve(FILE_NAME);
    Files.writeString(file, "# 用户注释\nenabled=TRUE  \n");
    var config = FloodAuthConfig.load(file);
    assertTrue(config.enabled());
    assertEquals(UUID.fromString("f09c6068-7cff-4679-9338-bc62b658ecc0"), config.clientId());
    assertEquals(Duration.ofSeconds(30), config.ticketLifetime());
    assertEquals("# 用户注释\nenabled=TRUE  \n", Files.readString(file));
  }

  @Test
  void parsesTypedValuesAndIgnoresUnknownEntries() throws Exception {
    var file = directory.resolve(FILE_NAME);
    var expected =
        new FloodAuthConfig(
            true, UUID.fromString("12345678-1234-4234-8234-123456789abc"), Duration.ofSeconds(15));
    Files.writeString(
        file,
        """
        enabled=TrUe
        clientId=12345678-1234-4234-8234-123456789abc
        ticketLifetime=PT15S
        unknown=ignored
        """);
    assertEquals(expected, FloodAuthConfig.load(file));
    for (String enabled : Set.of("false", "[]", "typo", "")) {
      Files.writeString(file, "enabled=" + enabled + "\nclientId=\nticketLifetime=PT0.001S\n");
      assertEquals(
          new FloodAuthConfig(false, null, Duration.ofMillis(1)), FloodAuthConfig.load(file));
    }
  }

  @Test
  void rejectsInvalidSettingsWithoutOverwritingTheFile() throws Exception {
    var file = directory.resolve(FILE_NAME);
    for (String input :
        Set.of(
            "enabled=true\nclientId=",
            "clientId=invalid",
            "clientId=null",
            "ticketLifetime=PT0S",
            "ticketLifetime=-PT1S",
            "ticketLifetime=PT0.0001S",
            "ticketLifetime=",
            "ticketLifetime=invalid",
            "ticketLifetime=30s",
            "ticketLifetime=null",
            "ticketLifetime=PT9223372036854775807S")) {
      Files.writeString(file, input);
      var error =
          assertThrows(IllegalArgumentException.class, () -> FloodAuthConfig.load(file), input);
      assertTrue(error.getMessage().contains(file.toString()), error.getMessage());
      assertNotNull(error.getCause());
      assertEquals(input, Files.readString(file));
    }
  }

  @Test
  void readsDurationsDirectlyWithoutAThirtySecondLimit() throws Exception {
    var file = directory.resolve(FILE_NAME);
    Files.writeString(file, "ticketLifetime=PT5M\n");
    assertEquals(Duration.ofMinutes(5), FloodAuthConfig.load(file).ticketLifetime());
    Files.writeString(file, "ticketLifetime=PT0.5S\n");
    assertEquals(Duration.ofMillis(500), FloodAuthConfig.load(file).ticketLifetime());
  }

  @Test
  void validationMessagesUseCurrentRecordComponentNames() {
    for (Duration lifetime : new Duration[] {null, Duration.ZERO}) {
      var error =
          assertThrows(
              IllegalArgumentException.class, () -> new FloodAuthConfig(false, null, lifetime));
      assertMentionsField(error, Duration.class);
    }
    var error =
        assertThrows(
            IllegalArgumentException.class,
            () -> new FloodAuthConfig(true, null, Duration.ofSeconds(30)));
    assertAll(
        () -> assertMentionsField(error, UUID.class),
        () -> assertMentionsField(error, boolean.class));
  }

  private static void assertMentionsField(IllegalArgumentException error, Class<?> type) {
    // These component types are unique; derive names so refactors cannot leave stale expectations.
    String name =
        Arrays.stream(FloodAuthConfig.class.getRecordComponents())
            .filter(component -> component.getType() == type)
            .findFirst()
            .orElseThrow()
            .getName();
    assertTrue(
        Pattern.compile("\\b" + Pattern.quote(name) + "\\b").matcher(error.getMessage()).find(),
        () -> "Missing field '" + name + "' in: " + error.getMessage());
  }
}
