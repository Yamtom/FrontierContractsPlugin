package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BlueMapVillagesTest {

    @TempDir Path tempDir;

    @Test void decodesRealVillagePoolIdsAndRejectsInvalidOnes() {
        UUID worldId = UUID.fromString("ee50ffb0-8457-42d5-bffc-e18ef7650f98");

        var spawn = BlueMapVillages.decodePool("v-ee50ffb0845742d5bffce18ef7650f98_-6_-6");
        assertNotNull(spawn);
        assertEquals(worldId, spawn.worldId());
        assertEquals(-6, spawn.minChunkX());
        assertEquals(-6, spawn.minChunkZ());
        assertEquals(-6 * 16 + 64, spawn.blockX());
        assertEquals(-6 * 16 + 64, spawn.blockZ());

        var west = BlueMapVillages.decodePool("v-ee50ffb0845742d5bffce18ef7650f98_-1j_2");
        assertNotNull(west);
        assertEquals(Integer.parseInt("-1j", 36) * 16 + 64, west.blockX());
        assertEquals(2 * 16 + 64, west.blockZ());

        var north = BlueMapVillages.decodePool("v-ee50ffb0845742d5bffce18ef7650f98_-6_-e");
        assertNotNull(north);
        assertEquals(Integer.parseInt("-e", 36) * 16 + 64, north.blockZ());

        var south = BlueMapVillages.decodePool("v-ee50ffb0845742d5bffce18ef7650f98_c_17");
        assertNotNull(south);
        assertEquals(Integer.parseInt("c", 36) * 16 + 64, south.blockX());
        assertEquals(Integer.parseInt("17", 36) * 16 + 64, south.blockZ());

        var east = BlueMapVillages.decodePool("v-ee50ffb0845742d5bffce18ef7650f98_10_b");
        assertNotNull(east);
        assertEquals(Integer.parseInt("10", 36) * 16 + 64, east.blockX());
        assertEquals(Integer.parseInt("b", 36) * 16 + 64, east.blockZ());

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
        assertTrue(html.contains("<div class=\"ymc-poi-card\">"));
        assertTrue(html.contains("ymc-poi-name\">Ясенпілля &lt;Тест&gt;</span>"));
        assertTrue(html.contains("ymc-poi-biome\">Рівнина</span>"));
        assertTrue(html.contains("📚 Школа господарів і ремесла · 3/8"));
        assertFalse(html.contains("Інструменти &amp; лагодження"));
        assertTrue(html.contains("🏛 Комора: Збудовано (+50% складу)"));
        assertTrue(html.contains("ymc-poi-foot"));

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
        assertTrue(wipHtml.contains("📚 Скрипторій: 0/8 книг"));
        assertTrue(wipHtml.contains("🏛 Комора: Будується: етап 2 із 3"));
    }

    @Test void translatesUkrainianEnchantmentsAndMaterials() {
        assertEquals("Лагодження I", BlueMapVillages.enchantmentLabelUk("minecraft:mending", 1));
        assertEquals("Ефективність V", BlueMapVillages.enchantmentLabelUk("minecraft:efficiency", 5));
        assertEquals("Custom Enchant II", BlueMapVillages.enchantmentLabelUk("dnt:custom_enchant", 2));
        assertEquals("Дубова колода", BlueMapVillages.materialLabelUk("OAK_LOG"));
        assertEquals("Бруківка", BlueMapVillages.materialLabelUk("ITEM:COBBLESTONE"));
        assertEquals("Книга: Лагодження I (копія)", BlueMapVillages.materialLabelUk("ENCHANTED_BOOK|minecraft:mending|1|copy"));
        assertEquals("смарагд", BlueMapVillages.emeraldWord(1));
        assertEquals("смарагди", BlueMapVillages.emeraldWord(3));
        assertEquals("смарагдів", BlueMapVillages.emeraldWord(12));
    }

    @Test void formatsRichDetailHtmlWithMoodsOrdersBooksAndGranary() {
        var moods = List.of(
            new BlueMapVillages.MoodPin("Після нальоту", "Тини в тріски", true),
            new BlueMapVillages.MoodPin("Зима", "Піч горить", false)
        );
        var orders = List.of(
            new BlueMapVillages.OrderPin(12, "Дубові колоди", "SUPPLY", "OAK_LOG", "Дубова колода",
                8, 16, "COBBLESTONE", "Бруківка", 44, true, 1_800_000_000L, "Будують хату")
        );
        var books = List.of(
            new BlueMapVillages.BookPin("minecraft:mending", "Лагодження I", 1, "Yamtom_",
                8, 6, Map.of("PAPER", 3, "LEATHER", 1), 22, "SPECIALTY")
        );
        var granary = new BlueMapVillages.GranaryPin(true, "Комора", false, 1, 3, "Стіни", 50, 48, 2,
            "Будується: етап 2 із 3",
            List.of(new BlueMapVillages.StageNeedPin("OAK_LOG", "Дубова колода", 16, 48)));
        var pin = new BlueMapVillages.VillagePin(
            "v-ee50ffb0845742d5bffce18ef7650f98_-6_-6",
            "Дубопілля", "Рівнина",
            "Школа господарів і ремесла", "Інструменти",
            1, 8, "Будується: етап 2 із 3", false,
            "adventure", -64, 72, -64, "PLAINS",
            moods, orders, books, granary, null
        );

        String html = BlueMapVillages.formatDetailHtml(pin);
        assertTrue(html.contains("⚔ Після нальоту"));
        assertTrue(html.contains("ymc-poi-pill is-raid"));
        assertTrue(html.contains("Зима"));
        assertTrue(html.contains("🏛 Комора: Будується: етап 2 із 3 (48%)"));
        assertTrue(html.contains("🔥 Дубові колоди · 8/16 → 44 Бруківка"));
        assertTrue(html.contains("Лагодження I · 6 💎 (8 коп.)"));
    }

    @Test void formatsPublicVillagesJsonWithoutLeakingAdminFields() {
        var books = List.of(
            new BlueMapVillages.BookPin("minecraft:mending", "Лагодження I", 1, "Yamtom_",
                12, 6, Map.of("PAPER", 3), 22, "SPECIALTY")
        );
        var orders = List.of(
            new BlueMapVillages.OrderPin(7, "Бруківка \"свіжа\"", "SUPPLY", "COBBLESTONE", "Бруківка",
                0, 32, "WHEAT", "Пшениця", 16, false, 1_800_000_000L, "Муляр ремонтує")
        );
        var pin = new BlueMapVillages.VillagePin(
            "v-ee50ffb0845742d5bffce18ef7650f98_-6_-6",
            "Дубопілля", "Рівнина",
            "Школа господарів і ремесла", "Інструменти",
            1, 8, "Ще не будується", false,
            "adventure", -64, 72, -64, "PLAINS",
            List.of(), orders, books, null,
            new BlueMapVillages.WorkshopPin(true, 2, 4, 8, 16, null)
        );
        String json = BlueMapVillages.formatPublicJson(List.of(pin), "Зима", 1_798_709_000_000L);
        assertTrue(json.contains("\"season\":\"Зима\""));
        assertTrue(json.contains("\"title\":\"Бруківка \\\"свіжа\\\"\""));
        assertTrue(json.contains("\"titleUk\":\"Лагодження I\""));
        assertTrue(json.contains("\"Папір\":3"));
        assertTrue(json.contains("\"workshop\":{\"active\":true"));
        assertFalse(json.contains("\"admin\":true"));
        assertFalse(json.contains("openPersonal"));
        assertFalse(json.contains("sinkItems"));
    }

    @Test void formatsAdminCncJsonAndReadsSharedToken() throws Exception {
        Path pluginsDir = tempDir.resolve("plugins");
        Path cncData = pluginsDir.resolve("ChartersAndCommerce");
        Path ymcData = pluginsDir.resolve("YMCAdventure");
        Files.createDirectories(cncData);
        Files.createDirectories(ymcData);
        assertNull(BlueMapVillages.readSharedAdminToken(cncData));

        String validTok = "0123456789abcdef0123456789abcdef";
        Files.writeString(ymcData.resolve("bluemap_admin_token.txt"), validTok + "\n", StandardCharsets.UTF_8);
        assertEquals(validTok, BlueMapVillages.readSharedAdminToken(cncData));

        var pool = new BlueMapVillages.AdminPoolPin(
            "v-ee50ffb0845742d5bffce18ef7650f98_-6_-6", "Дубопілля", true,
            "adventure", -64, 72, -64, "Рівнина", false,
            2, 1, 3,
            List.of(new BlueMapVillages.StockPin("COBBLESTONE", "Бруківка", 120, 512)),
            List.of(new BlueMapVillages.StockPin("WHEAT", "Пшениця", 16, 0)),
            12, 48, 64, 1, 0, 5, 3
        );
        var snap = new BlueMapVillages.AdminSnapshot(5, 2, 7, 1, 14, 62, 0, List.of(pool));
        String json = BlueMapVillages.formatAdminJson(snap, 1_798_709_000_000L);
        assertTrue(json.contains("\"admin\":true"));
        assertTrue(json.contains("\"totalVillages\":5"));
        assertTrue(json.contains("\"restingCount\":2"));
        assertTrue(json.contains("\"burnedEmeralds24h\":14"));
        assertTrue(json.contains("\"closedOrderDiscrepancies\":0"));
        assertTrue(json.contains("\"cap\":512"));
        assertTrue(json.contains("\"completedBatches\":3"));
    }

    @Test void persistsVillageBellCoordinatesAndMovesThemOnAdoptPool() throws Exception {
        Path dbFile = tempDir.resolve("orders-bells.db");
        String oldPool = "v-ee50ffb0845742d5bffce18ef7650f98_-5_-5";
        String newPool = "v-ee50ffb0845742d5bffce18ef7650f98_-6_-6";
        try (var store = new OrderStore(dbFile, Clock.systemUTC())) {
            store.registerSettlement(oldPool);
            store.saveVillageBell(oldPool, "adventure", -70, 66, -72, false);
            assertEquals(new OrderStore.BellPos("adventure", -70, 66, -72), store.villageBell(oldPool));

            // overwrite=false не перезаписує існуючий дзвін
            store.saveVillageBell(oldPool, "adventure", 10, 70, 10, false);
            assertEquals(-70, store.villageBell(oldPool).x());

            // overwrite=true оновлює (наприклад, через /orders board)
            store.saveVillageBell(oldPool, "adventure", -68, 67, -71, true);
            assertEquals(new OrderStore.BellPos("adventure", -68, 67, -71), store.villageBell(oldPool));

            store.adoptPool(oldPool, newPool);
            assertNull(store.villageBell(oldPool));
            assertEquals(new OrderStore.BellPos("adventure", -68, 67, -71), store.villageBell(newPool));
            assertEquals(Map.of(newPool, new OrderStore.BellPos("adventure", -68, 67, -71)), store.allVillageBells());
        }
    }
}
