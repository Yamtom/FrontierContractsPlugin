package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class SurplusAndGroupsTest {
    private static final class Time extends Clock {
        long seconds = 1_800_000_000L;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochSecond(seconds); }
    }

    @TempDir Path dir;
    private final Time time = new Time();
    private OrderStore db;

    @BeforeEach void open() throws Exception { db = new OrderStore(dir.resolve("orders.db"), time); }
    @AfterEach void close() throws Exception { db.close(); }

    @Test void surplusMarketPicksDeterministicallyAndRespectsStorageCap() {
        var market = new SurplusMarket(true, 2, 64, 256, 24, 16, 16, List.of(
            new SurplusMarket.Item("ANDESITE", "Андезит", 128, 3, ""),
            new SurplusMarket.Item("GRANITE", "Граніт", 128, 3, ""),
            new SurplusMarket.Item("DIORITE", "Діорит", 128, 3, ""),
            new SurplusMarket.Item("COPPER_INGOT", "Мідь", 64, 6, "")
        ));
        var first = market.dailyPicks("v-one", time.seconds);
        var repeat = market.dailyPicks("v-one", time.seconds + 3600);
        assertEquals(2, first.size());
        assertEquals(first, repeat, "Same UTC day must produce identical daily picks");

        var capped = market.dailyCandidates("v-one", time.seconds, item -> 64);
        assertFalse(capped.isEmpty());
        for (var c : capped) {
            assertEquals("EMERALD", c.spec().reward());
            assertTrue(c.spec().goal() <= 64, "Surplus order must respect storage.cap");
        }
    }

    @Test void biomeCatalogLoadsFortyEntriesFromConfigYamlWithFallback() throws Exception {
        String yaml = Files.readString(Path.of("src/main/resources/config.yml"), StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertFalse(yaml.contains("\t"), "config.yml must not contain tabs");
        int start = yaml.indexOf("  biome-trades:");
        int end = yaml.indexOf("  surplus:", start);
        assertTrue(start > 0 && end > start, "Missing orders.biome-trades section");
        String section = yaml.substring(start, end);
        for (VillageTrade trade : VillageTrade.values()) {
            assertTrue(section.contains("    " + trade.name() + ":"), "Missing biome " + trade.name());
        }
        long entries = section.lines().filter(l -> l.startsWith("      - {")).count();
        assertEquals(40, entries, "Expected 5 biomes × 8 trade resources in config.yml");

        // Verify BiomeCatalog built-in behavior & fallback
        var custom = new BiomeCatalog(Map.of(VillageTrade.PLAINS,
            BiomeCatalog.candidatesFor(VillageTrade.PLAINS, 0,
                new BiomeCatalog.Entry("Морква", "CARROT", 16, "WHEAT", 8, "Фермер", true, 64))));
        assertEquals(1, custom.resourceCount(VillageTrade.PLAINS));
        assertEquals(2, custom.forTrade(VillageTrade.PLAINS).size());
        assertEquals(VillageTrade.TAIGA.catalog().size(), custom.forTrade(VillageTrade.TAIGA).size());
        assertEquals(VillageTrade.PLAINS.catalog().size(), BiomeCatalog.DEFAULT.forTrade(VillageTrade.PLAINS).size());
    }

    @Test void materialGroupsMatchSubstituteAndRecordProjectMix() throws Exception {
        var groups = MaterialGroups.DEFAULT;
        assertTrue(MaterialGroups.isGroup("#LOGS"));
        assertTrue(groups.matches("#LOGS", "SPRUCE_LOG"));
        assertTrue(groups.matches("#WOOL", "BLACK_WOOL"));
        assertTrue(groups.matches("#STONE", "COBBLED_DEEPSLATE"));
        assertFalse(groups.matches("#LOGS", "COBBLESTONE"));

        db.transaction(() -> {
            db.registerVillageTrade("v-mix", VillageTrade.TAIGA);
            db.seed("v-mix", "EMERALD", 100);
            db.resolve(db.prepare("builder", "SPRUCE_LOG", 40), true);
            db.resolve(db.prepare("builder", "OAK_LOG", 20), true);
            var site = db.startProject("v-mix", Project.TOWNHALL);
            long orderId = db.publishForProject(site, new Spec("Ратуша · Стіни", Spec.Kind.SUPPLY,
                "#LOGS", "", "", 60, "EMERALD", 6, 48));
            db.contributeWithItem(orderId, "builder", Spec.Kind.SUPPLY, 40, "SPRUCE_LOG", groups);
            db.contributeWithItem(orderId, "builder", Spec.Kind.SUPPLY, 20, "OAK_LOG", groups);
            return null;
        });

        assertEquals(0, db.quantity("builder", "SPRUCE_LOG"));
        assertEquals(0, db.quantity("builder", "OAK_LOG"));
        var site = db.project("v-mix", Project.TOWNHALL);
        var mix = db.projectMaterialMix(site.id());
        assertEquals(40L, mix.get("#LOGS").get("SPRUCE_LOG"));
        assertEquals(20L, mix.get("#LOGS").get("OAK_LOG"));

        var ratios = MaterialGroups.ratios(mix.get("#LOGS"));
        assertEquals(40.0 / 60.0, ratios.get("SPRUCE_LOG"), 0.001);
        assertEquals(20.0 / 60.0, ratios.get("OAK_LOG"), 0.001);
        assertEquals("SPRUCE_LOG", MaterialGroups.pickByRatio(mix.get("#LOGS"), 0, 3, "OAK_LOG"));
        assertEquals("OAK_LOG", MaterialGroups.pickByRatio(mix.get("#LOGS"), 2, 3, "SPRUCE_LOG"));
    }
}
