package io.github.aqni.floodauth.auth;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import org.junit.jupiter.api.Test;

class XuidTest {
  @Test
  void preservesCanonicalValuesAcrossTheUnsignedRange() throws Exception {
    for (String value :
        new String[] {
          "0", "1", "42", "9223372036854775807", "9223372036854775808", "18446744073709551615"
        }) {
      var xuid = Xuid.parse(value);
      assertEquals(Long.parseUnsignedLong(value), xuid.value());
      assertEquals(value, xuid.toString());
      try (var input = new ObjectInputStream(new ByteArrayInputStream(serialize(xuid)))) {
        assertEquals(xuid, input.readObject());
      }
    }
  }

  @Test
  void rejectsInvalidTextAndUnsignedOverflow() {
    for (String value :
        new String[] {
          null,
          "",
          "-1",
          " 42",
          "42 ",
          "42\n",
          "4.2",
          "18446744073709551616",
          "100000000000000000000"
        }) {
      assertThrows(NumberFormatException.class, () -> Xuid.parse(value), "XUID: " + value);
    }
  }

  @Test
  void supportsUnsignedBitsAndNormalizesAcceptedText() {
    assertEquals("0", new Xuid(0).toString());
    assertEquals(new Xuid(0), Xuid.parse("0"));
    assertEquals("9223372036854775808", new Xuid(Long.MIN_VALUE).toString());
    assertEquals("18446744073709551615", new Xuid(-1).toString());
    assertEquals(new Xuid(-1), Xuid.parse("18446744073709551615"));
    assertEquals(new Xuid(0), Xuid.parse("00"));
    for (String value : new String[] {"+42", "042", "\uFF14\uFF12"}) {
      assertEquals(new Xuid(42), Xuid.parse(value));
      assertEquals("42", Xuid.parse(value).toString());
    }
  }

  private static byte[] serialize(Xuid xuid) throws Exception {
    var bytes = new ByteArrayOutputStream();
    try (var output = new ObjectOutputStream(bytes)) {
      output.writeObject(xuid);
    }
    return bytes.toByteArray();
  }
}
