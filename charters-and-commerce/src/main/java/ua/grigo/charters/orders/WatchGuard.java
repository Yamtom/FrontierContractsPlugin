package ua.grigo.charters.orders;

/**
 * Чисті правила поведінки фізичного вартового голема поселення (без Bukkit, покрито JUnit).
 * Стан активності, списання хліба та сповіщення зберігає {@code OrderStore} / {@code Services.Watch}.
 */
final class WatchGuard {
    static final double WALK_BACK_DISTANCE_SQ = 24.0 * 24.0;
    static final double TELEPORT_DISTANCE_SQ = 40.0 * 40.0;
    static final long RESPAWN_COOLDOWN_SECONDS = 600L;

    enum Action {
        NONE,
        SPAWN,
        WALK_BACK,
        TELEPORT,
        DEPART
    }

    private WatchGuard() {}

    static Action decide(boolean watchActive, boolean golemPresent, double distanceSq, boolean onRespawnCooldown) {
        if (!watchActive) {
            return golemPresent ? Action.DEPART : Action.NONE;
        }
        if (!golemPresent) {
            return onRespawnCooldown ? Action.NONE : Action.SPAWN;
        }
        if (distanceSq > TELEPORT_DISTANCE_SQ) {
            return Action.TELEPORT;
        }
        if (distanceSq > WALK_BACK_DISTANCE_SQ) {
            return Action.WALK_BACK;
        }
        return Action.NONE;
    }

    static String golemDisplayName(String villageTitle) {
        if (villageTitle == null || villageTitle.isBlank()) {
            return "Вартовий села";
        }
        return "Вартовий · " + SignBoard.fit(villageTitle, 20);
    }
}
