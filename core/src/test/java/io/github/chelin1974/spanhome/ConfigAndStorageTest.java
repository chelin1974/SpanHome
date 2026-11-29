package io.github.chelin1974.spanhome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.chelin1974.spanhome.SpanHomeConfig.ConfigException;
import io.github.chelin1974.spanhome.homekit.AccessoryIds;
import io.github.chelin1974.spanhome.homekit.HomeKitNames;
import io.github.chelin1974.spanhome.span.PanelCredentials;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ConfigAndStorageTest {

  private static SpanHomeConfig config(final String json) throws Exception {
    final var file = Files.createTempDirectory("span").resolve("span-home.config.json");
    Files.writeString(file, json);
    return SpanHomeConfig.load(file);
  }

  @Test
  @DisplayName("rooms match circuits by name, panel and name, or ID; the first room listed wins")
  void rooms() throws Exception {
    final SpanHomeConfig config = config("{\"panels\":[{\"serial\":\"nj-2410-00h2v\"}],"
        + "\"rooms\":{\"Kitchen\":[\"oven\",\"Second: Fridge\"],\"Garage\":[\"abc123\",\"Oven\"]}}");
    assertEquals("Kitchen", config.roomOf("Main", "Oven", "x"));
    assertEquals("Kitchen", config.roomOf("Second", "Fridge", "y"));
    assertEquals(null, config.roomOf("Main", "Fridge", "y"));
    assertEquals("Garage", config.roomOf("Main", "EV Charger", "ABC123"));
    assertEquals(null, config("{\"panels\":[{\"serial\":\"nj-2410-00h2v\"}]}").roomOf("Main", "Oven", "x"));
  }

  @Test
  @DisplayName("combinedCircuits names a circuit's group, and needs at least two circuits per entry")
  void combinedCircuits() throws Exception {
    final SpanHomeConfig config = config("{\"panels\":[{\"serial\":\"nj-2410-00h2v\"}],"
        + "\"combinedCircuits\":{\"Garage\":[\"Second: Garage\",\"Second: Garage 2\"]}}");
    assertEquals("Garage", config.combinedNameOf("Second", "Garage 2", "x"));
    assertEquals("Garage", config.combinedNameOf("Second", "Garage", "y"));
    assertEquals(null, config.combinedNameOf("Main", "Garage", "y"));
    assertThrows(ConfigException.class, () -> config("{\"panels\":[{\"serial\":\"nj-2410-00h2v\"}],"
        + "\"combinedCircuits\":{\"Garage\":[\"Garage\"]}}"));
  }

  @Test
  @DisplayName("a trailing * matches names starting with the rest, optionally on one panel")
  void prefixMatch() throws Exception {
    final SpanHomeConfig config = config("{\"panels\":[{\"serial\":\"nj-2410-00h2v\"}],"
        + "\"rooms\":{\"Bedroom\":[\"Master bed*\"],\"Shop\":[\"Second: Lights*\"]},\"readOnlyCircuits\":[\"AC*\"]}");
    assertEquals("Bedroom", config.roomOf("Second", "Master bed/bathroom Charlie's side", "x"));
    assertEquals("Shop", config.roomOf("Second", "Lights, Outlets / Master bedroom", "x"));
    assertEquals(null, config.roomOf("Main", "Lights, Outlets", "x"));
    assertFalse(config.isSwitchable("Second", "AC condenser 2", "x"));
    assertTrue(config.isSwitchable("Second", "Pool", "x"));
  }

  @Test
  @DisplayName("every circuit is switchable when switchCircuits is not given")
  void switchableByDefault() throws Exception {
    final SpanHomeConfig config = config("{\"panels\":[{\"serial\":\"nj-2410-00h2v\"}]}");
    assertTrue(config.isSwitchable("Main", "Hot Tub", "abc"));
    assertTrue(config.showWattsInHome);
    assertTrue(config.showPanelPower);
  }

  @Test
  @DisplayName("readOnlyCircuits overrides switchCircuits, but has no wildcard")
  void readOnlyExceptions() throws Exception {
    final SpanHomeConfig config =
        config("{\"panels\":[{\"serial\":\"a\"}],\"readOnlyCircuits\":[\"Furnace\",\"Main: Sub Zero\"]}");
    assertFalse(config.isSwitchable("Main", "Furnace", "x"));
    assertFalse(config.isSwitchable("Main", "Sub Zero", "x"));
    assertTrue(config.isSwitchable("Second", "Sub Zero", "x"));
    assertTrue(config.isSwitchable("Main", "Oven", "x"));

    final SpanHomeConfig star = config("{\"panels\":[{\"serial\":\"a\"}],\"readOnlyCircuits\":[\"*\"]}");
    assertTrue(star.isSwitchable("Main", "Oven", "x"));
  }

  @Test
  @DisplayName("only a circuit named in switchCircuits counts as named, not one matched by *")
  void namedVersusWildcard() throws Exception {
    final SpanHomeConfig all = config("{\"panels\":[{\"serial\":\"a\"}]}");
    assertFalse(all.isNamedInSwitchCircuits("Main", "Sub Zero", "x"));

    final SpanHomeConfig named = config("{\"panels\":[{\"serial\":\"a\"}],\"switchCircuits\":[\"Sub Zero\"]}");
    assertTrue(named.isNamedInSwitchCircuits("Main", "Sub Zero", "x"));
  }

  @Test
  @DisplayName("an explicit switchCircuits list still limits switching to those circuits")
  void explicitList() throws Exception {
    final SpanHomeConfig config = config("{\"panels\":[{\"serial\":\"a\"}],\"switchCircuits\":[\"Pool\"]}");
    assertTrue(config.isSwitchable("Main", "Pool", "x"));
    assertFalse(config.isSwitchable("Main", "Oven", "x"));
  }

  @Test
  @DisplayName("switchCircuits matches a name, a panel-qualified name, an ID or *")
  void switchMatching() throws Exception {
    final SpanHomeConfig config =
        config("{\"panels\":[{\"serial\":\"a\"}],\"switchCircuits\":[\"hot tub\",\"Garage: EV Charger\",\"ID-1\"]}");
    assertTrue(config.isSwitchable("Main", "Hot Tub", "x"));
    assertTrue(config.isSwitchable("Garage", "EV Charger", "x"));
    assertFalse(config.isSwitchable("Main", "EV Charger", "x"), "qualified to the Garage panel only");
    assertTrue(config.isSwitchable("Main", "Other", "id-1"));

    final SpanHomeConfig all = config("{\"panels\":[{\"serial\":\"a\"}],\"switchCircuits\":[\"*\"]}");
    assertTrue(all.isSwitchable("Main", "Anything", "x"));
  }

  @Test
  @DisplayName("* does not hide every circuit")
  void hiddenNoWildcard() throws Exception {
    final SpanHomeConfig config = config("{\"panels\":[{\"serial\":\"a\"}],\"hiddenCircuits\":[\"*\"]}");
    assertFalse(config.isHidden("Main", "Hot Tub", "x"));
  }

  @Test
  @DisplayName("the host defaults to the panel's .local name")
  void defaultHost() throws Exception {
    final SpanHomeConfig config = config("{\"panels\":[{\"serial\":\"nj-2410-00h35\",\"name\":\"Garage\"}]}");
    assertEquals("span-nj-2410-00h35.local", config.panels.get(0).host());
    assertEquals("Garage", config.panels.get(0).label());
  }

  @Test
  @DisplayName("a config with no panels is rejected with a usable message")
  void noPanels() {
    final ConfigException error = assertThrows(ConfigException.class, () -> config("{}"));
    assertTrue(error.getMessage().contains("serial"), error.getMessage());
  }

  @Test
  @DisplayName("accessory IDs survive a restart, and new circuits get new IDs")
  void stableIds() throws Exception {
    final var file = Files.createTempDirectory("span").resolve("ids.json");
    final var first = AccessoryIds.load(file);
    final var hotTub = first.idFor("hot-tub");
    final var fridge = first.idFor("fridge");
    first.save();

    final var second = AccessoryIds.load(file);
    assertEquals(fridge, second.idFor("fridge"));
    assertEquals(hotTub, second.idFor("hot-tub"));
    assertEquals(Math.max(hotTub, fridge) + 1, second.idFor("new-circuit"));
    assertTrue(hotTub >= 2, "1 is the bridge");
  }

  @Test
  @DisplayName("credentials are written owner-only and never printed")
  void credentials() throws Exception {
    final var file = Files.createTempDirectory("span").resolve("creds.json");
    final var panel = new PanelCredentials.Panel();
    panel.serial = "nj-2410-00h2v";
    panel.host = "span-nj-2410-00h2v.local";
    panel.brokerUsername = "nj-2410-00h2v";
    panel.brokerPassword = "super-secret";
    panel.caCertificate = "-----BEGIN CERTIFICATE-----";
    PanelCredentials.load(file).put(panel);

    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    assertEquals("super-secret", PanelCredentials.load(file).get("nj-2410-00h2v").orElseThrow().brokerPassword);
    assertFalse(panel.toString().contains("super-secret"));
  }

  @Test
  @DisplayName("credentials are found whatever case the panel reported its serial in")
  void credentialsIgnoreCase() throws Exception {
    final var file = Files.createTempDirectory("span").resolve("creds.json");
    final var panel = new PanelCredentials.Panel();
    panel.serial = "NJ-2410-00H2V";
    panel.brokerPassword = "pw";
    PanelCredentials.load(file).put(panel);

    final var loaded = PanelCredentials.load(file);
    assertTrue(loaded.get("nj-2410-00h2v").isPresent());

    final var again = new PanelCredentials.Panel();
    again.serial = "nj-2410-00h2v";
    again.brokerPassword = "pw2";
    loaded.put(again);
    assertEquals(List.of("nj-2410-00h2v"), PanelCredentials.load(file).serials(), "no duplicate entry");
  }

  @Test
  @DisplayName("names are cleaned to what HomeKit accepts")
  void names() {
    assertEquals("Hot Tub", HomeKitNames.clean("  Hot Tub ", "x"));
    assertEquals("EV Charger 50A", HomeKitNames.clean("EV Charger (50A)", "x"));
    assertEquals("Kitchen - Fridge", HomeKitNames.clean("Kitchen / - Fridge!", "x").replaceAll("\\s+", " "));
    assertEquals("Circuit 7", HomeKitNames.clean("***", "Circuit 7"));
    assertEquals("Maya's Room", HomeKitNames.clean("Maya\u2019s Room", "x"));
    assertEquals("Outlets Laundry", HomeKitNames.clean("Outlets / Laundry", "x"));
    assertEquals("Lights 2", HomeKitNames.unique("Lights", List.of("lights")));
  }

  /**
   * Pins what the javadoc on {@code firmware} claims, which was its only specification. The
   * two bridges sharing this class described it with different examples - both correct, at
   * different levels of generality - so both shapes are covered here.
   */
  @Test
  @DisplayName("firmware strings become HomeKit x.y.z versions")
  void firmware() {
    // The first three runs of digits, each read as a number so leading zeros go.
    assertEquals("3.202633.4", HomeKitNames.firmware("spanos3/r202633/04"));
    assertEquals("2.4.17", HomeKitNames.firmware("v2.4.17-b3"));
    assertEquals("1.2.3", HomeKitNames.firmware("1.2.3"));

    // Fewer than three runs pads with zeros.
    assertEquals("2.4.0", HomeKitNames.firmware("2.4"));
    assertEquals("7.0.0", HomeKitNames.firmware("7"));

    // Nothing usable falls back.
    assertEquals("1.0.0", HomeKitNames.firmware(null));
    assertEquals("1.0.0", HomeKitNames.firmware(""));
    assertEquals("1.0.0", HomeKitNames.firmware("no digits here"));
  }
}
