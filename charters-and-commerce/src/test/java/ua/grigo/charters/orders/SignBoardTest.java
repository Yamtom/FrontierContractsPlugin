package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SignBoardTest {
    @Test void triggerMatchesUkrainianAndEnglishCaseInsensitive() {
        assertTrue(SignBoard.isTrigger("[Дошка]"));
        assertTrue(SignBoard.isTrigger("  [дошка] "));
        assertTrue(SignBoard.isTrigger("[Замовлення]"));
        assertTrue(SignBoard.isTrigger("[ORDERS]"));
        assertTrue(SignBoard.isTrigger("[board]"));
        assertFalse(SignBoard.isTrigger("Дошка"));
        assertFalse(SignBoard.isTrigger("[Shop]"));
        assertFalse(SignBoard.isTrigger(""));
        assertFalse(SignBoard.isTrigger(null));
    }

    @Test void layoutBuildsRightHand3x2GridForAllFourFacings() {
        // SOUTH (0, +1): facing player standing at +Z looking -Z; player's right is +X, left is -X
        var south = SignBoard.layout(0, 1);
        assertEquals(new SignBoard.Offset(0, 0, 0), south.get(SignBoard.Panel.MAIN));
        assertEquals(new SignBoard.Offset(-1, 0, 0), south.get(SignBoard.Panel.ORDERS));
        assertEquals(new SignBoard.Offset(1, 0, 0), south.get(SignBoard.Panel.SCRIPTORIUM));
        assertEquals(new SignBoard.Offset(0, -1, 0), south.get(SignBoard.Panel.PROJECT));
        assertEquals(new SignBoard.Offset(-1, -1, 0), south.get(SignBoard.Panel.STOCK));
        assertEquals(new SignBoard.Offset(1, -1, 0), south.get(SignBoard.Panel.ACCOUNT));

        // NORTH (0, -1): facing player standing at -Z looking +Z; player's right is -X, left is +X
        var north = SignBoard.layout(0, -1);
        assertEquals(new SignBoard.Offset(1, 0, 0), north.get(SignBoard.Panel.ORDERS));
        assertEquals(new SignBoard.Offset(-1, 0, 0), north.get(SignBoard.Panel.SCRIPTORIUM));

        // EAST (+1, 0): player's right is -Z, left is +Z
        var east = SignBoard.layout(1, 0);
        assertEquals(new SignBoard.Offset(0, 0, 1), east.get(SignBoard.Panel.ORDERS));
        assertEquals(new SignBoard.Offset(0, 0, -1), east.get(SignBoard.Panel.SCRIPTORIUM));

        // WEST (-1, 0): player's right is +Z, left is -Z
        var west = SignBoard.layout(-1, 0);
        assertEquals(new SignBoard.Offset(0, 0, -1), west.get(SignBoard.Panel.ORDERS));
        assertEquals(new SignBoard.Offset(0, 0, 1), west.get(SignBoard.Panel.SCRIPTORIUM));
    }

    @Test void resolvePoolQuerySupportsBlankSharedFullIdSuffixAndName() {
        String spawn = "v-ee50ffb0845742d5bffce18ef7650f98_-6_-6";
        String north = "v-ee50ffb0845742d5bffce18ef7650f98_-6_-e";
        var pools = List.of(spawn, north);
        var names = Map.of(spawn, "Яснопілля", north, "Дубгород");

        assertNull(SignBoard.resolvePoolQuery("", "system", pools, names));
        assertEquals("system", SignBoard.resolvePoolQuery("спільний", "system", pools, names));
        assertEquals("system", SignBoard.resolvePoolQuery("system", "system", pools, names));
        assertEquals(spawn, SignBoard.resolvePoolQuery(spawn, "system", pools, names));
        assertEquals(spawn, SignBoard.resolvePoolQuery("-6_-6", "system", pools, names));
        assertEquals(north, SignBoard.resolvePoolQuery("дубгород", "system", pools, names));
        assertEquals(spawn, SignBoard.resolvePoolQuery("ясн", "system", pools, names));
        assertThrows(IllegalArgumentException.class,
            () -> SignBoard.resolvePoolQuery("невідоме", "system", pools, names));
    }

    @Test void panelLinesAlwaysReturnFourShortLinesForVillageAndShared() {
        var village = new SignBoard.Snapshot("v-test", "ДужедовганазваселаЯкаНеВлізе", true, 3,
            2, 8, "Школа господарів і ремесла", "Комора", 1, 3, false, "Зима", "Брук 32 · Дуб 16");
        var shared = new SignBoard.Snapshot("system", "Спільні замовлення", false, 0,
            0, 0, "", "", 0, 0, false, "", "Порожньо");

        for (var panel : SignBoard.Panel.values()) {
            var vLines = SignBoard.panelLines(panel, village);
            assertEquals(4, vLines.size(), panel.name());
            for (String line : vLines) assertTrue(line.length() <= 15, panel + ": " + line);

            var sLines = SignBoard.panelLines(panel, shared);
            assertEquals(4, sLines.size(), panel.name());
            for (String line : sLines) assertTrue(line.length() <= 15, panel + ": " + line);
        }
        assertEquals("книг: 2/8", SignBoard.panelLines(SignBoard.Panel.SCRIPTORIUM, village).get(2));
        assertEquals("Етап 2 з 3", SignBoard.panelLines(SignBoard.Panel.PROJECT, village).get(1));
        assertEquals("відкрито: 3", SignBoard.panelLines(SignBoard.Panel.ORDERS, village).get(1));
    }

    @Test void ensuredVillageNameResolvesByExactCaseInsensitiveAndPrefixQuery(@TempDir Path tempDir) throws Exception {
        String pool = "v-ee50ffb0845742d5bffce18ef7650f98_-1j_2";
        try (var store = new OrderStore(tempDir.resolve("orders-sign.db"), Clock.systemUTC())) {
            store.registerSettlement(pool);
            String generated = store.ensureVillageName(pool,
                new VillageNames.Context(VillageTrade.PLAINS, VillageNames.Terrain.OPEN, VillageNames.Landmark.NONE));
            var allNames = store.allVillageNames();
            var settlements = store.settlements();
            assertEquals(generated, allNames.get(pool));
            assertEquals(pool, SignBoard.resolvePoolQuery(generated, "system", settlements, allNames));
            assertEquals(pool, SignBoard.resolvePoolQuery(generated.toLowerCase(java.util.Locale.ROOT), "system", settlements, allNames));
            assertEquals(pool, SignBoard.resolvePoolQuery(generated.substring(0, 4), "system", settlements, allNames));
            assertEquals(pool, SignBoard.resolvePoolQuery("-1j_2", "system", settlements, allNames));
        }
    }

    @Test void supportOffsetAndProtectionMatchMountGeometry() {
        // WALL: facing SOUTH (0, +1) -> support is behind at NORTH (0, 0, -1); block->sign offset is (0, 0, +1)
        assertEquals(new SignBoard.Offset(0, 0, -1), SignBoard.supportOffset(SignBoard.Mount.WALL, 0, 1));
        assertTrue(SignBoard.isProtectedBySupport(new SignBoard.Offset(0, 0, 1), SignBoard.Mount.WALL, 0, 1));
        assertFalse(SignBoard.isProtectedBySupport(new SignBoard.Offset(0, 0, -1), SignBoard.Mount.WALL, 0, 1));
        assertFalse(SignBoard.isProtectedBySupport(new SignBoard.Offset(1, 0, 0), SignBoard.Mount.WALL, 0, 1));
        assertFalse(SignBoard.isProtectedBySupport(new SignBoard.Offset(0, 1, 0), SignBoard.Mount.WALL, 0, 1));
        assertFalse(SignBoard.isProtectedBySupport(new SignBoard.Offset(0, -1, 0), SignBoard.Mount.WALL, 0, 1));

        // Other 3 WALL facings
        assertEquals(new SignBoard.Offset(0, 0, 1), SignBoard.supportOffset(SignBoard.Mount.WALL, 0, -1));
        assertTrue(SignBoard.isProtectedBySupport(new SignBoard.Offset(0, 0, -1), SignBoard.Mount.WALL, 0, -1));

        assertEquals(new SignBoard.Offset(-1, 0, 0), SignBoard.supportOffset(SignBoard.Mount.WALL, 1, 0));
        assertTrue(SignBoard.isProtectedBySupport(new SignBoard.Offset(1, 0, 0), SignBoard.Mount.WALL, 1, 0));

        assertEquals(new SignBoard.Offset(1, 0, 0), SignBoard.supportOffset(SignBoard.Mount.WALL, -1, 0));
        assertTrue(SignBoard.isProtectedBySupport(new SignBoard.Offset(-1, 0, 0), SignBoard.Mount.WALL, -1, 0));

        // FLOOR (standing sign): support is below (0, -1, 0); block->sign offset is UP (0, +1, 0)
        assertEquals(new SignBoard.Offset(0, -1, 0), SignBoard.supportOffset(SignBoard.Mount.FLOOR, 0, 0));
        assertTrue(SignBoard.isProtectedBySupport(new SignBoard.Offset(0, 1, 0), SignBoard.Mount.FLOOR, 0, 0));
        assertFalse(SignBoard.isProtectedBySupport(new SignBoard.Offset(0, -1, 0), SignBoard.Mount.FLOOR, 0, 0));
        assertFalse(SignBoard.isProtectedBySupport(new SignBoard.Offset(1, 0, 0), SignBoard.Mount.FLOOR, 0, 0));

        // CEILING (hanging sign): support is above (0, +1, 0); block->sign offset is DOWN (0, -1, 0)
        assertEquals(new SignBoard.Offset(0, 1, 0), SignBoard.supportOffset(SignBoard.Mount.CEILING, 0, 0));
        assertTrue(SignBoard.isProtectedBySupport(new SignBoard.Offset(0, -1, 0), SignBoard.Mount.CEILING, 0, 0));
        assertFalse(SignBoard.isProtectedBySupport(new SignBoard.Offset(0, 1, 0), SignBoard.Mount.CEILING, 0, 0));
        assertFalse(SignBoard.isProtectedBySupport(new SignBoard.Offset(0, 0, 1), SignBoard.Mount.CEILING, 0, 0));
    }
}
