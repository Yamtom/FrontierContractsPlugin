package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class WatchGuardTest {

    @Test void decideHandlesAllActiveAndInactiveStates() {
        // Неактивна варта
        assertEquals(WatchGuard.Action.NONE, WatchGuard.decide(false, false, 0.0, false));
        assertEquals(WatchGuard.Action.DEPART, WatchGuard.decide(false, true, 0.0, false));
        assertEquals(WatchGuard.Action.DEPART, WatchGuard.decide(false, true, 900.0, true));

        // Активна варта без голема
        assertEquals(WatchGuard.Action.SPAWN, WatchGuard.decide(true, false, 0.0, false));
        assertEquals(WatchGuard.Action.NONE, WatchGuard.decide(true, false, 0.0, true));

        // Активна варта з големом
        assertEquals(WatchGuard.Action.NONE, WatchGuard.decide(true, true, 0.0, false));
        assertEquals(WatchGuard.Action.NONE, WatchGuard.decide(true, true, 24.0 * 24.0, false));
        assertEquals(WatchGuard.Action.WALK_BACK, WatchGuard.decide(true, true, 24.1 * 24.1, false));
        assertEquals(WatchGuard.Action.WALK_BACK, WatchGuard.decide(true, true, 40.0 * 40.0, false));
        assertEquals(WatchGuard.Action.TELEPORT, WatchGuard.decide(true, true, 40.1 * 40.1, false));
    }

    @Test void paidWatchNeverClaimsAGolemThatIsNotThere() {
        assertNull(WatchGuard.trouble(true, false, 0));
        assertNull(WatchGuard.trouble(true, false, -30));
        // Без дзвона голема нема де поставити, хоч би що казали інші ознаки.
        assertTrue(WatchGuard.trouble(false, true, 90).startsWith("Не видно дзвона"));
        assertTrue(WatchGuard.trouble(true, true, 90).startsWith("Голему нема де стати"));
        assertTrue(WatchGuard.trouble(true, false, 90).contains("новий вийде через"));
    }

    @Test void displayNameHandlesBlankNormalAndLongVillageTitles() {
        assertEquals("Вартовий села", WatchGuard.golemDisplayName(null));
        assertEquals("Вартовий села", WatchGuard.golemDisplayName("   "));
        assertEquals("Вартовий · Лугоград", WatchGuard.golemDisplayName("Лугоград"));
        String longName = WatchGuard.golemDisplayName("ДужеДовгаНазваПоселенняУТайзі");
        assertTrue(longName.startsWith("Вартовий · "));
        assertTrue(longName.endsWith("…"));
        assertTrue(longName.length() <= "Вартовий · ".length() + 20);
    }
}
