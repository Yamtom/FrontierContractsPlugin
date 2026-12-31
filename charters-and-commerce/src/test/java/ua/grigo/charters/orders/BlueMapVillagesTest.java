package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class BlueMapVillagesTest {

    @Test void decodesRealVillagePoolIdsAndRejectsInvalidOnes() {
        UUID worldId = UUID.fromString("ee50ffb0-8457-42d5-bffc-e18ef7650f98");

        var spawn = BlueMapVillages.decodePool("v-ee50ffb0845742d5bffce18ef7650f98_-6_-6");
        assertNotNull(spawn);
        assertEquals(worldId, spawn.worldId());
        assertEquals(-6 * 16 + 32, spawn.blockX());
        assertEquals(-6 * 16 + 32, spawn.blockZ());

        var west = BlueMapVillages.decodePool("v-ee50ffb0845742d5bffce18ef7650f98_-1j_2");
        assertNotNull(west);
        assertEquals(Integer.parseInt("-1j", 36) * 16 + 32, west.blockX());
        assertEquals(2 * 16 + 32, west.blockZ());

        var north = BlueMapVillages.decodePool("v-ee50ffb0845742d5bffce18ef7650f98_-6_-e");
        assertNotNull(north);
        assertEquals(Integer.parseInt("-e", 36) * 16 + 32, north.blockZ());

        var south = BlueMapVillages.decodePool("v-ee50ffb0845742d5bffce18ef7650f98_c_17");
        assertNotNull(south);
        assertEquals(Integer.parseInt("c", 36) * 16 + 32, south.blockX());
        assertEquals(Integer.parseInt("17", 36) * 16 + 32, south.blockZ());

        var east = BlueMapVillages.decodePool("v-ee50ffb0845742d5bffce18ef7650f98_10_b");
        assertNotNull(east);
        assertEquals(Integer.parseInt("10", 36) * 16 + 32, east.blockX());
        assertEquals(Integer.parseInt("b", 36) * 16 + 32, east.blockZ());

        assertNull(BlueMapVillages.decodePool("system"));
        assertNull(BlueMapVillages.decodePool(null));
        assertNull(BlueMapVillages.decodePool("v-short_1_2"));
        assertNull(BlueMapVillages.decodePool("v-ee50ffb0845742d5bffce18ef7650f98_1"));
    }

    @Test void formatsEscapedUkrainianDetailHtml() {
        var pin = new BlueMapVillages.VillagePin(
            "v-ee50ffb0845742d5bffce18ef7650f98_-6_-6",
            "Ясенпілля <Тест>",
            "Рівнина",
            "Школа господарів і ремесла",
            "Інструменти & лагодження",
            3, 8,
            "Збудовано (+50% складу)",
            true
        );
        assertEquals("assets/ymc-village-granary.svg", pin.iconAddress());
        String html = BlueMapVillages.formatDetailHtml(pin);
        assertTrue(html.contains("<b>Ясенпілля &lt;Тест&gt;</b>"));
        assertTrue(html.contains("Біом: Рівнина"));
        assertTrue(html.contains("Скрипторій: Школа господарів і ремесла <i>(Інструменти &amp; лагодження)</i>"));
        assertTrue(html.contains("Книг у каталозі: 3/8"));
        assertTrue(html.contains("Комора: Збудовано (+50% складу)"));

        var wipPin = new BlueMapVillages.VillagePin(
            "v-ee50ffb0845742d5bffce18ef7650f98_-6_-e",
            "Тихдолина",
            "Тайга",
            null, null, 0, 8,
            "Будується: етап 2 із 3",
            false
        );
        assertEquals("assets/ymc-village.svg", wipPin.iconAddress());
        String wipHtml = BlueMapVillages.formatDetailHtml(wipPin);
        assertTrue(wipHtml.contains("Скрипторій: 0/8 книг"));
        assertTrue(wipHtml.contains("Комора: Будується: етап 2 із 3"));
    }
}
