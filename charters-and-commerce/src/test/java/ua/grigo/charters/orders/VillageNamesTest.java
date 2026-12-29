package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VillageNamesTest {
    @TempDir Path dir;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-29T21:00:00Z"), ZoneOffset.UTC);

    @Test void joinHandlesVowelsAndConsonantsCleanly() {
        assertEquals("Смерекобір", VillageNames.join("Смерек", "бір"));
        assertEquals("Ясенопілля", VillageNames.join("Ясен", "пілля"));
        assertEquals("Озеряри", VillageNames.join("Озер", "яри"));
        assertEquals("Хвойгольм", VillageNames.join("Хвой", "гольм"));
        assertEquals("Тихіній", VillageNames.join("Тихі", "іній"));
        assertTrue(VillageNames.join("ДужеДовгаОсноваНазви", "ДужеДовгийСуфікс").length() <= 24);
    }

    @Test void generateIsDeterministicAndCollisionFreeAcrossManyVillages() {
        var ctx = new VillageNames.Context(VillageTrade.TAIGA, VillageNames.Terrain.FOREST, VillageNames.Landmark.NONE);
        String first = VillageNames.generate("v-abc_1_2", ctx, Set.of());
        assertEquals(first, VillageNames.generate("v-abc_1_2", ctx, Set.of()));
        assertFalse(first.isBlank());

        Set<String> taken = new HashSet<>();
        for (int i = 0; i < 60; i++) {
            String name = VillageNames.generate("v-world_" + i + "_0", ctx, taken);
            assertTrue(name.length() <= 24, "too long: " + name);
            assertTrue(taken.add(name.toLowerCase()), "duplicate name: " + name);
        }
        assertEquals(60, taken.size());
    }

    @Test void generateReflectsBiomeTerrainAndLandmarkFilters() {
        String smithy = VillageNames.generate("v-p_1_1",
            new VillageNames.Context(VillageTrade.PLAINS, VillageNames.Terrain.OPEN, VillageNames.Landmark.SMITHY), Set.of());
        assertTrue(smithy.startsWith("Кузн") || smithy.startsWith("Рудн") || smithy.startsWith("Ковал")
            || smithy.startsWith("Заліз") || smithy.startsWith("Горн") || smithy.startsWith("Молот"), smithy);

        String library = VillageNames.generate("v-p_1_2",
            new VillageNames.Context(VillageTrade.TAIGA, VillageNames.Terrain.OPEN, VillageNames.Landmark.LIBRARY), Set.of());
        assertTrue(library.startsWith("Книж") || library.startsWith("Писар") || library.startsWith("Свит")
            || library.startsWith("Грамот") || library.startsWith("Хронік") || library.startsWith("Мудр"), library);

        String harbor = VillageNames.generate("v-p_1_3",
            new VillageNames.Context(VillageTrade.PLAINS, VillageNames.Terrain.WATER, VillageNames.Landmark.HARBOR), Set.of());
        assertTrue(harbor.startsWith("Прист") || harbor.startsWith("Риб") || harbor.startsWith("Човн")
            || harbor.startsWith("Якір") || harbor.startsWith("Берег") || harbor.startsWith("Хвиль"), harbor);

        String farm = VillageNames.generate("v-p_1_4",
            new VillageNames.Context(VillageTrade.DESERT, VillageNames.Terrain.OPEN, VillageNames.Landmark.FARM), Set.of());
        assertTrue(farm.startsWith("Жнив") || farm.startsWith("Хліб") || farm.startsWith("Млин")
            || farm.startsWith("Жито") || farm.startsWith("Зерн") || farm.startsWith("Полі"), farm);
    }

    @Test void namesPersistAcrossReopenRemainImmutableAndMigrateWithAdoptPool() throws Exception {
        Path dbFile = dir.resolve("orders.db");
        String assigned1;
        String assigned2;
        try (var db = new OrderStore(dbFile, CLOCK)) {
            var ctx1 = new VillageNames.Context(VillageTrade.TAIGA, VillageNames.Terrain.FOREST, VillageNames.Landmark.SMITHY);
            assigned1 = db.ensureVillageName("v-legacy_1_1", ctx1);
            // Changing terrain/landmark later MUST NOT rename the village
            var changedCtx = new VillageNames.Context(VillageTrade.DESERT, VillageNames.Terrain.WATER, VillageNames.Landmark.HARBOR);
            assertEquals(assigned1, db.ensureVillageName("v-legacy_1_1", changedCtx));

            // Collision with another village's name picks a distinct name
            assigned2 = db.ensureVillageName("v-other_2_2", ctx1);
            assertNotEquals(assigned1.toLowerCase(), assigned2.toLowerCase());

            // adoptPool transfers the stored name to the new structure-based pool ID
            db.adoptPool("v-legacy_1_1", "v-new_1_1");
            assertNull(db.villageName("v-legacy_1_1"));
            assertEquals(assigned1, db.villageName("v-new_1_1"));
        }

        try (var reopened = new OrderStore(dbFile, CLOCK)) {
            assertEquals(assigned1, reopened.villageName("v-new_1_1"));
            assertEquals(assigned2, reopened.villageName("v-other_2_2"));
            assertEquals(2, reopened.allVillageNames().size());
        }
    }
}
