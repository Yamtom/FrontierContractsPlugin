package ua.grigo.charters.orders;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure layout, trigger matching, village lookup, and text rendering for commandless
 * 1-sign or 3x2 wall-sign boards created in Survival with {@code [Дошка]} / {@code [Замовлення]}.
 */
final class SignBoard {
    enum Panel { MAIN, ORDERS, SCRIPTORIUM, PROJECT, STOCK, ACCOUNT }
    enum Mount { WALL, FLOOR, CEILING }
    record Offset(int dx, int dy, int dz) {}
    record Snapshot(String pool, String title, boolean settlement, int openOrders,
                    int usedBooks, int maxBooks, String specialtyLabel,
                    String projectTitle, int projectStage, int projectStages, boolean projectDone,
                    String moodName, String stockLine) {}

    private static final int MAX_LINE = 15;

    private SignBoard() {}

    static Panel parsePanel(String raw) {
        if (raw == null || raw.isBlank()) return Panel.MAIN;
        try {
            return Panel.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return Panel.MAIN;
        }
    }

    static boolean isTrigger(String line0) {
        if (line0 == null) return false;
        String norm = line0.trim().toLowerCase(Locale.ROOT);
        return norm.equals("[дошка]") || norm.equals("[замовлення]")
            || norm.equals("[orders]") || norm.equals("[board]");
    }

    /**
     * Offsets for a 3x2 wall-sign grid anchored at the top-center sign ({@link Panel#MAIN}),
     * given the wall sign's outward facing vector (facing toward the player reading it).
     */
    static Map<Panel, Offset> layout(int facingX, int facingZ) {
        // Facing toward the player: looking at the sign, player's right is (+facingZ, -facingX).
        int rx = facingZ;
        int rz = -facingX;
        int lx = -facingZ;
        int lz = facingX;
        var map = new LinkedHashMap<Panel, Offset>();
        map.put(Panel.MAIN, new Offset(0, 0, 0));
        map.put(Panel.ORDERS, new Offset(lx, 0, lz));
        map.put(Panel.SCRIPTORIUM, new Offset(rx, 0, rz));
        map.put(Panel.PROJECT, new Offset(0, -1, 0));
        map.put(Panel.STOCK, new Offset(lx, -1, lz));
        map.put(Panel.ACCOUNT, new Offset(rx, -1, rz));
        return map;
    }

    /**
     * Resolves line 2 of a {@code [Дошка]} sign to a target pool ID.
     * Returns {@code null} when {@code rawQuery} is blank so the caller uses the local village or shared pool.
     */
    static String resolvePoolQuery(String rawQuery, String sharedPool,
                                   Collection<String> knownSettlements,
                                   Map<String, String> names) {
        String q = rawQuery == null ? "" : rawQuery.trim();
        if (q.isEmpty()) return null;
        String ql = q.toLowerCase(Locale.ROOT);
        if (ql.equals("system") || ql.equals("спільний") || ql.equals("спільні")
            || (sharedPool != null && ql.equals(sharedPool.toLowerCase(Locale.ROOT)))) {
            return sharedPool == null || sharedPool.isEmpty() ? "system" : sharedPool;
        }

        if (knownSettlements != null) {
            for (String pool : knownSettlements) {
                if (pool != null && pool.equalsIgnoreCase(q)) return pool;
            }
        }
        if (names != null) {
            for (var entry : names.entrySet()) {
                if (entry.getValue() != null && entry.getValue().trim().equalsIgnoreCase(q)) {
                    return entry.getKey();
                }
            }
        }
        if (knownSettlements != null) {
            var suffixMatches = knownSettlements.stream()
                .filter(p -> p != null && (p.toLowerCase(Locale.ROOT).endsWith("_" + ql)
                    || p.toLowerCase(Locale.ROOT).endsWith(ql)))
                .distinct().toList();
            if (suffixMatches.size() == 1) return suffixMatches.getFirst();
            if (suffixMatches.size() > 1) {
                throw new IllegalArgumentException("Знайдено кілька сіл за кодом «" + q + "». Вкажи точнішу назву або повніший код (наприклад, -6_-6).");
            }
        }
        if (names != null && q.length() >= 3) {
            var prefixMatches = names.entrySet().stream()
                .filter(e -> e.getValue() != null && e.getValue().trim().toLowerCase(Locale.ROOT).startsWith(ql))
                .map(Map.Entry::getKey)
                .distinct().toList();
            if (prefixMatches.size() == 1) return prefixMatches.getFirst();
            if (prefixMatches.size() > 1) {
                throw new IllegalArgumentException("Знайдено кілька сіл на «" + q + "». Напиши повну назву села або короткий код (наприклад, -6_-6).");
            }
        }
        throw new IllegalArgumentException("Село «" + q + "» не знайдено. Напиши назву відкритого села або його код (наприклад, -6_-6) у 2-му рядку.");
    }

    static List<String> panelLines(Panel panel, Snapshot s) {
        return switch (panel) {
            case MAIN -> List.of(
                "══ ДОШКА ══",
                fit(s.title(), MAX_LINE),
                fit(s.moodName() != null && !s.moodName().isBlank()
                    ? s.moodName()
                    : (s.settlement() ? "Живе село" : "Спільний фонд"), MAX_LINE),
                "ПКМ · відкрити"
            );
            case ORDERS -> List.of(
                "ЗАМОВЛЕННЯ",
                "відкрито: " + s.openOrders(),
                s.openOrders() > 0 ? "Є активні" : "Очікує запит",
                "ПКМ · список"
            );
            case SCRIPTORIUM -> s.settlement() && s.maxBooks() > 0
                ? List.of(
                    "СКРИПТОРІЙ",
                    fit(s.specialtyLabel() != null && !s.specialtyLabel().isBlank()
                        ? s.specialtyLabel() : "Архів чарів", MAX_LINE),
                    "книг: " + s.usedBooks() + "/" + s.maxBooks(),
                    "ПКМ · каталог"
                )
                : List.of(
                    "СКРИПТОРІЙ",
                    "Лише в селах",
                    "",
                    "ПКМ · дошка"
                );
            case PROJECT -> s.settlement() && s.projectStages() > 0
                ? List.of(
                    fit(s.projectTitle() == null || s.projectTitle().isBlank() ? "КОМОРА" : s.projectTitle().toUpperCase(Locale.ROOT), MAX_LINE),
                    s.projectDone() ? "ЗБУДОВАНО!" : "Етап " + (s.projectStage() + 1) + " з " + s.projectStages(),
                    s.projectDone() ? "Вкладники" : "Збір триває",
                    "ПКМ · проєкт"
                )
                : List.of(
                    "ПРОЄКТ СЕЛА",
                    "Лише в селах",
                    "",
                    "ПКМ · дошка"
                );
            case STOCK -> List.of(
                "ЗАПАСИ",
                fit(s.stockLine() != null && !s.stockLine().isBlank() ? s.stockLine() : "Перевір склад", MAX_LINE),
                s.settlement() ? "і пожертви" : "спільний фонд",
                "ПКМ · склад"
            );
            case ACCOUNT -> List.of(
                "МІЙ РАХУНОК",
                "Нагороди",
                "книги й вантаж",
                "ПКМ · забрати"
            );
        };
    }

    static Offset supportOffset(Mount mount, int facingX, int facingZ) {
        return switch (mount) {
            case WALL -> new Offset(-facingX, 0, -facingZ);
            case FLOOR -> new Offset(0, -1, 0);
            case CEILING -> new Offset(0, 1, 0);
        };
    }

    static boolean isProtectedBySupport(Offset blockToSign, Mount signMount, int signFacingX, int signFacingZ) {
        var support = supportOffset(signMount, signFacingX, signFacingZ);
        return blockToSign.dx() == -support.dx()
            && blockToSign.dy() == -support.dy()
            && blockToSign.dz() == -support.dz();
    }

    static String fit(String raw, int max) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.length() <= max) return t;
        return t.substring(0, Math.max(1, max - 1)) + "…";
    }
}
