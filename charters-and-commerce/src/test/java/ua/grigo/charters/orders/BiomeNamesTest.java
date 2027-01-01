package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BiomeNamesTest {

    private static final Pattern CYRILLIC = Pattern.compile("[\\p{IsCyrillic}]");

    @TempDir Path tempDir;

    @Test void coversAll95TerralithBiomesInUkrainian() {
        assertEquals(95, BiomeNames.terralithCount(), "must cover all 95 biomes of Terralith v2.6.5+26.3");

        var samples = List.of(
            "terralith:sakura_valley",
            "terralith:lavender_valley",
            "terralith:siberian_taiga",
            "terralith:snowy_cherry_grove",
            "terralith:desert_oasis",
            "terralith:yosemite_cliffs",
            "terralith:yellowstone",
            "terralith:cave/andesite_caves",
            "terralith:cave/frostfire_caves",
            "terralith:cave/underground_jungle",
            "terralith:skylands_autumn",
            "terralith:alpha_islands_winter"
        );
        for (String key : samples) {
            assertTrue(BiomeNames.hasKnownUk(key), "missing Terralith biome: " + key);
            String label = BiomeNames.labelUk(key);
            assertNotNull(label);
            assertFalse(label.isBlank());
            assertTrue(CYRILLIC.matcher(label).find(), "expected Cyrillic name for " + key + ", got: " + label);
        }
    }

    @Test void coversVanillaBiomesAndFormatsUnknownFallback() {
        assertEquals("Рівнини", BiomeNames.labelUk("minecraft:plains"));
        assertEquals("Рівнини", BiomeNames.labelUk("plains"));
        assertEquals("Вишневий гай", BiomeNames.labelUk("minecraft:cherry_grove"));
        assertEquals("Блідий сад", BiomeNames.labelUk("minecraft:pale_garden"));
        assertEquals("Глибока темрява", BiomeNames.labelUk("minecraft:deep_dark"));
        assertEquals("Багряний ліс", BiomeNames.labelUk("minecraft:crimson_forest"));
        assertEquals("Crystal Meadow", BiomeNames.labelUk("custom:crystal_meadow"));
        assertEquals("Crystal Cave", BiomeNames.labelUk("custom:cave/crystal_cave"));
        assertEquals("Невідомий біом", BiomeNames.labelUk(""));
        assertEquals("Невідомий біом", BiomeNames.labelUk(null));
    }

    @Test void infersClimateTradeProfileForTerralithAndVanilla() {
        assertEquals(VillageTrade.SNOWY, BiomeNames.inferVillageTrade("terralith:snowy_cherry_grove"));
        assertEquals(VillageTrade.SNOWY, BiomeNames.inferVillageTrade("terralith:glacial_chasm"));
        assertEquals(VillageTrade.SNOWY, BiomeNames.inferVillageTrade("terralith:alpha_islands_winter"));
        assertEquals(VillageTrade.DESERT, BiomeNames.inferVillageTrade("terralith:desert_oasis"));
        assertEquals(VillageTrade.DESERT, BiomeNames.inferVillageTrade("terralith:ancient_sands"));
        assertEquals(VillageTrade.SAVANNA, BiomeNames.inferVillageTrade("terralith:ashen_savanna"));
        assertEquals(VillageTrade.SAVANNA, BiomeNames.inferVillageTrade("terralith:savanna_badlands"));
        assertEquals(VillageTrade.TAIGA, BiomeNames.inferVillageTrade("terralith:siberian_taiga"));
        assertEquals(VillageTrade.TAIGA, BiomeNames.inferVillageTrade("terralith:yosemite_cliffs"));
        assertEquals(VillageTrade.TAIGA, BiomeNames.inferVillageTrade("terralith:yellowstone"));
        assertEquals(VillageTrade.PLAINS, BiomeNames.inferVillageTrade("terralith:lavender_valley"));
        assertEquals(VillageTrade.PLAINS, BiomeNames.inferVillageTrade("minecraft:plains"));
    }

    @Test void orderStorePersistsAndMigratesVillageBiomes() throws Exception {
        Path dbFile = tempDir.resolve("orders-biomes.db");
        String oldPool = "v-ee50ffb0845742d5bffce18ef7650f98_-5_-5";
        String newPool = "v-ee50ffb0845742d5bffce18ef7650f98_-6_-6";
        try (var store = new OrderStore(dbFile, Clock.systemUTC())) {
            store.registerSettlement(oldPool);
            store.saveVillageBiome(oldPool, "terralith:sakura_valley", false);
            assertEquals("terralith:sakura_valley", store.villageBiome(oldPool));

            // overwrite=false keeps original
            store.saveVillageBiome(oldPool, "minecraft:plains", false);
            assertEquals("terralith:sakura_valley", store.villageBiome(oldPool));

            // overwrite=true updates
            store.saveVillageBiome(oldPool, "terralith:lavender_valley", true);
            assertEquals("terralith:lavender_valley", store.villageBiome(oldPool));

            store.adoptPool(oldPool, newPool);
            assertNull(store.villageBiome(oldPool));
            assertEquals("terralith:lavender_valley", store.villageBiome(newPool));
            assertEquals(Map.of(newPool, "terralith:lavender_valley"), store.allVillageBiomes());
        }
    }
}
