package ua.grigo.charters.orders;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.World;

/**
 * Безпечний reflection-хук для шару BlueMap «Відкриті села», публічного JSON
 * {@code bluemap/web/ymc-villages.json} та приватного адмін-JSON
 * {@code bluemap/web/ymc-adm-cnc-<token>.json}.
 * Показує виключно відкриті гравцями села ({@code store.settlements()}), без спойлерів
 * і без форс-завантаження чанків.
 */
final class BlueMapVillages {

    static final String MARKER_SET_ID = "charters_villages";
    static final String MARKER_SET_LABEL = "Відкриті села";
    static final String PUBLIC_JSON_FILE = "ymc-villages.json";
    static final String ADMIN_JSON_PREFIX = "ymc-adm-cnc-";

    private static final Map<String, String> MATERIAL_UK = Map.ofEntries(
        Map.entry("COBBLESTONE", "Бруківка"),
        Map.entry("STONE", "Камінь"),
        Map.entry("STONE_BRICKS", "Кам'яна цегла"),
        Map.entry("OAK_LOG", "Дубова колода"),
        Map.entry("SPRUCE_LOG", "Ялинова колода"),
        Map.entry("BIRCH_LOG", "Березова колода"),
        Map.entry("SPRUCE_PLANKS", "Ялинові дошки"),
        Map.entry("OAK_PLANKS", "Дубові дошки"),
        Map.entry("WHEAT", "Пшениця"),
        Map.entry("BREAD", "Хліб"),
        Map.entry("HAY_BLOCK", "Сніп сіна"),
        Map.entry("IRON_INGOT", "Залізний злиток"),
        Map.entry("IRON_PICKAXE", "Залізна кирка"),
        Map.entry("GOLD_INGOT", "Золотий злиток"),
        Map.entry("DIAMOND", "Діамант"),
        Map.entry("EMERALD", "Смарагд"),
        Map.entry("PAPER", "Папір"),
        Map.entry("LEATHER", "Шкіра"),
        Map.entry("LAPIS_LAZULI", "Лазурит"),
        Map.entry("BOOK", "Книга"),
        Map.entry("BOOKSHELF", "Книжкова полиця"),
        Map.entry("LANTERN", "Ліхтар"),
        Map.entry("CHEST", "Скриня"),
        Map.entry("BRICKS", "Цегла"),
        Map.entry("COAL", "Вугілля"),
        Map.entry("CHARCOAL", "Деревне вугілля"),
        Map.entry("STRING", "Нитка"),
        Map.entry("FEATHER", "Перо"),
        Map.entry("ARROW", "Стріла"),
        Map.entry("BONE", "Кістка"),
        Map.entry("SAND", "Пісок"),
        Map.entry("SANDSTONE", "Пісковик"),
        Map.entry("GLASS", "Скло"),
        Map.entry("TERRACOTTA", "Теракота"),
        Map.entry("CLAY_BALL", "Глина"),
        Map.entry("SNOW_BLOCK", "Блок снігу"),
        Map.entry("ICE", "Лід"),
        Map.entry("PACKED_ICE", "Щільний лід"),
        Map.entry("WOOL", "Вовна"),
        Map.entry("WHITE_WOOL", "Біла вовна"),
        Map.entry("COPPER_INGOT", "Мідний злиток"),
        Map.entry("REDSTONE", "Редстоун"),
        Map.entry("COD", "Тріска"),
        Map.entry("SALMON", "Лосось"),
        Map.entry("ZOMBIE", "Зомбі"),
        Map.entry("SKELETON", "Скелет")
    );

    private static final Map<String, String> ENCHANTMENT_UK = Map.ofEntries(
        Map.entry("minecraft:protection", "Захист"),
        Map.entry("minecraft:fire_protection", "Вогнетривкість"),
        Map.entry("minecraft:feather_falling", "Невагомість"),
        Map.entry("minecraft:blast_protection", "Вибухостійкість"),
        Map.entry("minecraft:projectile_protection", "Захист від снарядів"),
        Map.entry("minecraft:respiration", "Дихання"),
        Map.entry("minecraft:aqua_affinity", "Рідна стихія"),
        Map.entry("minecraft:thorns", "Шипи"),
        Map.entry("minecraft:depth_strider", "Підводний хід"),
        Map.entry("minecraft:frost_walker", "Крижаний хід"),
        Map.entry("minecraft:soul_speed", "Швидкість душ"),
        Map.entry("minecraft:swift_sneak", "Прутке підкрадання"),
        Map.entry("minecraft:sharpness", "Гострота"),
        Map.entry("minecraft:smite", "Небесна кара"),
        Map.entry("minecraft:bane_of_arthropods", "Бич членистоногих"),
        Map.entry("minecraft:knockback", "Відкидання"),
        Map.entry("minecraft:fire_aspect", "Сила вогню"),
        Map.entry("minecraft:looting", "Грабіж"),
        Map.entry("minecraft:sweeping_edge", "Нищівне лезо"),
        Map.entry("minecraft:efficiency", "Ефективність"),
        Map.entry("minecraft:silk_touch", "Шовковий дотик"),
        Map.entry("minecraft:unbreaking", "Незламність"),
        Map.entry("minecraft:fortune", "Удача"),
        Map.entry("minecraft:power", "Сила"),
        Map.entry("minecraft:punch", "Ударна сила"),
        Map.entry("minecraft:flame", "Полум'я"),
        Map.entry("minecraft:infinity", "Нескінченність"),
        Map.entry("minecraft:luck_of_the_sea", "Морська удача"),
        Map.entry("minecraft:lure", "Приманка"),
        Map.entry("minecraft:loyalty", "Вірність"),
        Map.entry("minecraft:impaling", "Протикання"),
        Map.entry("minecraft:riptide", "Тягун"),
        Map.entry("minecraft:channeling", "Громовиця"),
        Map.entry("minecraft:multishot", "Потрійний постріл"),
        Map.entry("minecraft:quick_charge", "Швидке заряджання"),
        Map.entry("minecraft:piercing", "Пробивання"),
        Map.entry("minecraft:density", "Щільність"),
        Map.entry("minecraft:breach", "Прорив"),
        Map.entry("minecraft:wind_burst", "Порив вітру"),
        Map.entry("minecraft:lunge", "Випад"),
        Map.entry("minecraft:mending", "Лагодження"),
        Map.entry("minecraft:binding_curse", "Прокляття прив'язки"),
        Map.entry("minecraft:vanishing_curse", "Прокляття зникнення")
    );

    record Coords(UUID worldId, int blockX, int blockZ, int minChunkX, int minChunkZ) {}

    record MoodPin(String name, String line, boolean raid) {}

    record OrderPin(long id, String title, String kind, String target, String targetUk,
                    int done, int goal, String reward, String rewardUk, int amount,
                    boolean urgent, long endsUtc, String reason) {}

    record BookPin(String enchantmentKey, String titleUk, int level, String discoverer,
                   int copiesLeft, int emeralds, Map<String, Integer> materials,
                   int workMinutes, String fit) {}

    record StageNeedPin(String item, String itemUk, long have, int need) {}

    record GranaryPin(boolean enabled, String title, boolean done, int stage, int totalStages,
                      String stageTitle, int stockBonusPercent, int percent, int contributors,
                      String statusText, List<StageNeedPin> stageNeeds) {}

    record WorkshopPin(boolean active, long logs, int neededLogs, long planks, long reserved,
                       Long readyAtUtc) {}

    record VillagePin(String pool, String name, String biomeLabel,
                      String schoolTitle, String schoolSummary,
                      int booksUsed, int booksMax, String granaryStatus, boolean granaryDone,
                      String world, Integer x, Integer y, Integer z, String biome,
                      List<MoodPin> moods, List<OrderPin> openOrders, List<BookPin> books,
                      GranaryPin granary, WorkshopPin workshop) {

        VillagePin(String pool, String name, String biomeLabel,
                   String schoolTitle, String schoolSummary,
                   int booksUsed, int booksMax, String granaryStatus, boolean granaryDone) {
            this(pool, name, biomeLabel, schoolTitle, schoolSummary, booksUsed, booksMax,
                granaryStatus, granaryDone, null, null, null, null, null,
                List.of(), List.of(), List.of(), null, null);
        }

        VillagePin {
            moods = moods == null ? List.of() : List.copyOf(moods);
            openOrders = openOrders == null ? List.of() : List.copyOf(openOrders);
            books = books == null ? List.of() : List.copyOf(books);
        }

        String iconAddress() {
            return granaryDone ? "assets/ymc-village-granary.svg" : "assets/ymc-village.svg";
        }

        VillagePin withLocation(String worldName, int blockX, int blockY, int blockZ) {
            return new VillagePin(pool, name, biomeLabel, schoolTitle, schoolSummary,
                booksUsed, booksMax, granaryStatus, granaryDone,
                worldName, blockX, blockY, blockZ, biome,
                moods, openOrders, books, granary, workshop);
        }
    }

    record StockPin(String item, String itemUk, long qty, int cap) {}

    record AdminPoolPin(String pool, String name, boolean settlement, String world,
                        Integer x, Integer y, Integer z, String biomeLabel, boolean resting,
                        long openOrders, long openPersonal, long activeWorkers3d,
                        List<StockPin> stock, List<StockPin> consumed24h,
                        long sinkItems, long consumedItems, long projectConsumed,
                        long activeTranscriptions, long readyTranscriptions,
                        long claimedTranscriptions, long completedBatches) {
        AdminPoolPin withLocation(String worldName, int blockX, int blockY, int blockZ) {
            return new AdminPoolPin(pool, name, settlement, worldName, blockX, blockY, blockZ,
                biomeLabel, resting, openOrders, openPersonal, activeWorkers3d,
                stock, consumed24h, sinkItems, consumedItems, projectConsumed,
                activeTranscriptions, readyTranscriptions, claimedTranscriptions, completedBatches);
        }
    }

    record AdminSnapshot(int totalVillages, int restingCount, long totalOpenOrders,
                         long totalOpenPersonal, long burnedEmeralds24h, long burnedEmeraldsAll,
                         long closedOrderDiscrepancies, List<AdminPoolPin> pools) {}

    private BlueMapVillages() {}

    static String materialLabelUk(String key) {
        if (key == null || key.isBlank()) return "";
        if (Book.is(key)) {
            Book b = Book.parse(key);
            return "Книга: " + enchantmentLabelUk(b.enchantment(), b.level()) + (b.copy() ? " (копія)" : "");
        }
        String clean = key.startsWith("ITEM:") ? key.substring(5) : key;
        if (clean.startsWith("minecraft:")) clean = clean.substring("minecraft:".length());
        String upper = clean.toUpperCase(Locale.ROOT);
        String hit = MATERIAL_UK.get(upper);
        if (hit != null) return hit;
        return titleCaseFallback(clean);
    }

    static String enchantmentLabelUk(String key, int level) {
        if (key == null || key.isBlank()) return "Невідомі чари";
        String normalized = key.contains(":") ? key.toLowerCase(Locale.ROOT) : "minecraft:" + key.toLowerCase(Locale.ROOT);
        String name = ENCHANTMENT_UK.get(normalized);
        if (name == null) {
            String path = normalized.substring(normalized.indexOf(':') + 1);
            name = titleCaseFallback(path);
        }
        if (level <= 0) return name;
        return name + " " + roman(level);
    }

    private static String roman(int level) {
        return switch (level) {
            case 1 -> "I";
            case 2 -> "II";
            case 3 -> "III";
            case 4 -> "IV";
            case 5 -> "V";
            case 6 -> "VI";
            case 7 -> "VII";
            case 8 -> "VIII";
            case 9 -> "IX";
            case 10 -> "X";
            default -> String.valueOf(level);
        };
    }

    private static String titleCaseFallback(String raw) {
        String spaced = raw.replace('_', ' ').replace('/', ' ').trim();
        if (spaced.isEmpty()) return raw;
        StringBuilder sb = new StringBuilder(spaced.length());
        boolean cap = true;
        for (int i = 0; i < spaced.length(); i++) {
            char c = spaced.charAt(i);
            if (c == ' ' || c == '-') {
                sb.append(c);
                cap = true;
            } else if (cap) {
                sb.append(Character.toUpperCase(c));
                cap = false;
            } else {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    static String emeraldWord(int n) {
        int m100 = Math.abs(n) % 100;
        int m10 = m100 % 10;
        if (m100 >= 11 && m100 <= 14) return "смарагдів";
        if (m10 == 1) return "смарагд";
        if (m10 >= 2 && m10 <= 4) return "смарагди";
        return "смарагдів";
    }

    /**
     * Декодує ID поселення формату {@code v-<uuid32hex>_<chunkX36>_<chunkZ36>}
     * у приблизний центр структури в блоках. Повертає {@code null} для не-сіл або некоректних ID.
     */
    static Coords decodePool(String pool) {
        if (pool == null || !pool.startsWith("v-")) return null;
        String[] parts = pool.substring(2).split("_");
        if (parts.length != 3) return null;
        String hex = parts[0];
        if (hex.length() != 32) return null;
        try {
            String dashed = hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-"
                + hex.substring(12, 16) + "-" + hex.substring(16, 20) + "-" + hex.substring(20, 32);
            UUID worldId = UUID.fromString(dashed);
            int chunkX = Integer.parseInt(parts[1], 36);
            int chunkZ = Integer.parseInt(parts[2], 36);
            return new Coords(worldId, chunkX * 16 + 64, chunkZ * 16 + 64, chunkX, chunkZ);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    static String escapeHtml(String raw) {
        if (raw == null) return "";
        return raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;");
    }

    static String escapeJson(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    static Path resolveWebroot(Path pluginDataFolder) {
        Path absData = pluginDataFolder.toAbsolutePath().normalize();
        Path pluginsDir = absData.getParent();
        Path serverRoot = (pluginsDir != null && pluginsDir.getParent() != null)
            ? pluginsDir.getParent() : absData;
        return serverRoot.resolve("bluemap").resolve("web").normalize();
    }

    static String readSharedAdminToken(Path pluginDataFolder) {
        if (pluginDataFolder == null) return null;
        Path pluginsDir = pluginDataFolder.toAbsolutePath().normalize().getParent();
        if (pluginsDir == null) return null;
        Path tokenFile = pluginsDir.resolve("YMCAdventure").resolve("bluemap_admin_token.txt");
        if (!Files.isRegularFile(tokenFile)) return null;
        try {
            String raw = Files.readString(tokenFile, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
            return raw.matches("[a-f0-9]{24,64}") ? raw : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    static void writeAtomically(Path target, String content, Logger logger) {
        try {
            Path parent = target.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            Path tmp = parent.resolve(target.getFileName().toString() + ".tmp");
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException fallback) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            if (logger != null) {
                logger.log(Level.FINE, "[BlueMapVillages] Не вдалося записати " + target.getFileName() + ": " + ex.getMessage());
            }
        }
    }

    static String formatDetailHtml(VillagePin pin) {
        var sb = new StringBuilder();
        sb.append("<div class=\"ymc-poi-card\">");
        sb.append("<div class=\"ymc-poi-head\"><span class=\"ymc-poi-name\">")
            .append(escapeHtml(pin.name())).append("</span>");
        if (pin.biomeLabel() != null && !pin.biomeLabel().isBlank()) {
            sb.append("<span class=\"ymc-poi-biome\">").append(escapeHtml(pin.biomeLabel())).append("</span>");
        }
        sb.append("</div>");

        var metaParts = new ArrayList<String>();
        if (!pin.moods().isEmpty()) {
            var moodHtml = new StringBuilder("<div class=\"ymc-poi-moods\">");
            for (var m : pin.moods()) {
                moodHtml.append("<span class=\"ymc-poi-pill").append(m.raid() ? " is-raid" : "").append("\">")
                    .append(m.raid() ? "⚔ " : "").append(escapeHtml(m.name())).append("</span>");
            }
            moodHtml.append("</div>");
            metaParts.add(moodHtml.toString());
        }
        if (pin.schoolTitle() != null && !pin.schoolTitle().isBlank()) {
            String books = pin.booksMax() > 0 ? " · " + pin.booksUsed() + "/" + pin.booksMax() : "";
            metaParts.add("<div class=\"ymc-poi-line\">📚 " + escapeHtml(pin.schoolTitle()) + books + "</div>");
        } else if (pin.booksMax() > 0) {
            metaParts.add("<div class=\"ymc-poi-line\">📚 Скрипторій: " + pin.booksUsed() + "/" + pin.booksMax() + " книг</div>");
        }
        if (pin.granaryStatus() != null && !pin.granaryStatus().isBlank()) {
            String pct = (pin.granary() != null && pin.granary().enabled() && !pin.granary().done())
                ? " (" + pin.granary().percent() + "%)" : "";
            metaParts.add("<div class=\"ymc-poi-line\">🏛 Комора: " + escapeHtml(pin.granaryStatus()) + pct + "</div>");
        }
        if (!metaParts.isEmpty()) {
            sb.append("<div class=\"ymc-poi-meta\">");
            for (var part : metaParts) {
                sb.append(part);
            }
            sb.append("</div>");
        }

        if (!pin.openOrders().isEmpty()) {
            sb.append("<div class=\"ymc-poi-sec\"><div class=\"ymc-poi-sec-title\">Замовлення (")
                .append(pin.openOrders().size()).append(")</div><div class=\"ymc-poi-list\">");
            int shown = Math.min(3, pin.openOrders().size());
            for (int i = 0; i < shown; i++) {
                var o = pin.openOrders().get(i);
                sb.append("<div class=\"ymc-poi-item\">").append(o.urgent() ? "🔥 " : "")
                    .append(escapeHtml(o.title())).append(" · ")
                    .append(o.done()).append("/").append(o.goal())
                    .append(" → ").append(o.amount()).append(" ").append(escapeHtml(o.rewardUk()))
                    .append("</div>");
            }
            if (pin.openOrders().size() > shown) {
                sb.append("<div class=\"ymc-poi-more\">… та ще ").append(pin.openOrders().size() - shown).append("</div>");
            }
            sb.append("</div></div>");
        }

        if (!pin.books().isEmpty()) {
            sb.append("<div class=\"ymc-poi-sec\"><div class=\"ymc-poi-sec-title\">Доступні книги (")
                .append(pin.books().size()).append(")</div><div class=\"ymc-poi-list\">");
            int shown = Math.min(3, pin.books().size());
            for (int i = 0; i < shown; i++) {
                var b = pin.books().get(i);
                sb.append("<div class=\"ymc-poi-item\">").append(escapeHtml(b.titleUk()))
                    .append(" · ").append(b.emeralds()).append(" 💎 (").append(b.copiesLeft()).append(" коп.)</div>");
            }
            if (pin.books().size() > shown) {
                sb.append("<div class=\"ymc-poi-more\">… та ще ").append(pin.books().size() - shown).append("</div>");
            }
            sb.append("</div></div>");
        }

        sb.append("<div class=\"ymc-poi-foot\">Деталі й пошук: 🧭 Села і Чари</div>");
        sb.append("</div>");
        return sb.toString();
    }

    static String formatPublicJson(List<VillagePin> pins, String seasonName, long updatedAtMs) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"updatedAtMs\":").append(updatedAtMs)
            .append(",\"season\":\"").append(escapeJson(seasonName)).append("\"")
            .append(",\"villages\":[");
        if (pins != null) {
            for (int i = 0; i < pins.size(); i++) {
                if (i > 0) sb.append(",");
                appendVillageJson(sb, pins.get(i));
            }
        }
        sb.append("]}\n");
        return sb.toString();
    }

    private static void appendVillageJson(StringBuilder sb, VillagePin v) {
        sb.append("{")
            .append("\"pool\":\"").append(escapeJson(v.pool())).append("\",")
            .append("\"name\":\"").append(escapeJson(v.name())).append("\",")
            .append("\"world\":").append(v.world() == null ? "null" : "\"" + escapeJson(v.world()) + "\"").append(",")
            .append("\"x\":").append(v.x() == null ? "null" : v.x()).append(",")
            .append("\"y\":").append(v.y() == null ? "null" : v.y()).append(",")
            .append("\"z\":").append(v.z() == null ? "null" : v.z()).append(",")
            .append("\"biome\":\"").append(escapeJson(v.biome())).append("\",")
            .append("\"biomeLabel\":\"").append(escapeJson(v.biomeLabel())).append("\",")
            .append("\"schoolTitle\":\"").append(escapeJson(v.schoolTitle())).append("\",")
            .append("\"schoolSummary\":\"").append(escapeJson(v.schoolSummary())).append("\",")
            .append("\"booksUsed\":").append(v.booksUsed()).append(",")
            .append("\"booksMax\":").append(v.booksMax()).append(",")
            .append("\"granaryStatus\":\"").append(escapeJson(v.granaryStatus())).append("\",")
            .append("\"granaryDone\":").append(v.granaryDone()).append(",")
            .append("\"moods\":[");
        for (int i = 0; i < v.moods().size(); i++) {
            if (i > 0) sb.append(",");
            var m = v.moods().get(i);
            sb.append("{\"name\":\"").append(escapeJson(m.name())).append("\",")
                .append("\"line\":\"").append(escapeJson(m.line())).append("\",")
                .append("\"raid\":").append(m.raid()).append("}");
        }
        sb.append("],\"openOrders\":[");
        for (int i = 0; i < v.openOrders().size(); i++) {
            if (i > 0) sb.append(",");
            var o = v.openOrders().get(i);
            sb.append("{\"id\":").append(o.id()).append(",")
                .append("\"title\":\"").append(escapeJson(o.title())).append("\",")
                .append("\"kind\":\"").append(escapeJson(o.kind())).append("\",")
                .append("\"target\":\"").append(escapeJson(o.target())).append("\",")
                .append("\"targetUk\":\"").append(escapeJson(o.targetUk())).append("\",")
                .append("\"done\":").append(o.done()).append(",")
                .append("\"goal\":").append(o.goal()).append(",")
                .append("\"reward\":\"").append(escapeJson(o.reward())).append("\",")
                .append("\"rewardUk\":\"").append(escapeJson(o.rewardUk())).append("\",")
                .append("\"amount\":").append(o.amount()).append(",")
                .append("\"urgent\":").append(o.urgent()).append(",")
                .append("\"endsUtc\":").append(o.endsUtc()).append(",")
                .append("\"reason\":\"").append(escapeJson(o.reason())).append("\"}");
        }
        sb.append("],\"books\":[");
        for (int i = 0; i < v.books().size(); i++) {
            if (i > 0) sb.append(",");
            var b = v.books().get(i);
            sb.append("{\"enchantmentKey\":\"").append(escapeJson(b.enchantmentKey())).append("\",")
                .append("\"titleUk\":\"").append(escapeJson(b.titleUk())).append("\",")
                .append("\"level\":").append(b.level()).append(",")
                .append("\"discoverer\":\"").append(escapeJson(b.discoverer())).append("\",")
                .append("\"copiesLeft\":").append(b.copiesLeft()).append(",")
                .append("\"emeralds\":").append(b.emeralds()).append(",")
                .append("\"workMinutes\":").append(b.workMinutes()).append(",")
                .append("\"fit\":\"").append(escapeJson(b.fit())).append("\",")
                .append("\"materials\":{");
            if (b.materials() != null) {
                int j = 0;
                for (var entry : b.materials().entrySet()) {
                    if (j++ > 0) sb.append(",");
                    sb.append("\"").append(escapeJson(materialLabelUk(entry.getKey()))).append("\":").append(entry.getValue());
                }
            }
            sb.append("}}");
        }
        sb.append("],\"granary\":");
        if (v.granary() == null) {
            sb.append("null");
        } else {
            var g = v.granary();
            sb.append("{\"enabled\":").append(g.enabled()).append(",")
                .append("\"title\":\"").append(escapeJson(g.title())).append("\",")
                .append("\"done\":").append(g.done()).append(",")
                .append("\"stage\":").append(g.stage()).append(",")
                .append("\"totalStages\":").append(g.totalStages()).append(",")
                .append("\"stageTitle\":\"").append(escapeJson(g.stageTitle())).append("\",")
                .append("\"stockBonusPercent\":").append(g.stockBonusPercent()).append(",")
                .append("\"percent\":").append(Math.max(0, Math.min(100, g.percent()))).append(",")
                .append("\"contributors\":").append(g.contributors()).append(",")
                .append("\"statusText\":\"").append(escapeJson(g.statusText())).append("\",")
                .append("\"stageNeeds\":[");
            var needs = g.stageNeeds() == null ? List.<StageNeedPin>of() : g.stageNeeds();
            for (int i = 0; i < needs.size(); i++) {
                if (i > 0) sb.append(",");
                var n = needs.get(i);
                sb.append("{\"item\":\"").append(escapeJson(n.item())).append("\",")
                    .append("\"itemUk\":\"").append(escapeJson(n.itemUk())).append("\",")
                    .append("\"have\":").append(n.have()).append(",")
                    .append("\"need\":").append(n.need()).append("}");
            }
            sb.append("]}");
        }
        sb.append(",\"workshop\":");
        if (v.workshop() == null) {
            sb.append("null");
        } else {
            var w = v.workshop();
            sb.append("{\"active\":").append(w.active()).append(",")
                .append("\"logs\":").append(w.logs()).append(",")
                .append("\"neededLogs\":").append(w.neededLogs()).append(",")
                .append("\"planks\":").append(w.planks()).append(",")
                .append("\"reserved\":").append(w.reserved()).append(",")
                .append("\"readyAtUtc\":").append(w.readyAtUtc() == null ? "null" : w.readyAtUtc())
                .append("}");
        }
        sb.append("}");
    }

    static String formatAdminJson(AdminSnapshot snap, long updatedAtMs) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"admin\":true,\"updatedAtMs\":").append(updatedAtMs)
            .append(",\"totalVillages\":").append(snap.totalVillages())
            .append(",\"restingCount\":").append(snap.restingCount())
            .append(",\"totalOpenOrders\":").append(snap.totalOpenOrders())
            .append(",\"totalOpenPersonal\":").append(snap.totalOpenPersonal())
            .append(",\"burnedEmeralds24h\":").append(snap.burnedEmeralds24h())
            .append(",\"burnedEmeraldsAll\":").append(snap.burnedEmeraldsAll())
            .append(",\"closedOrderDiscrepancies\":").append(snap.closedOrderDiscrepancies())
            .append(",\"pools\":[");
        var pools = snap.pools() == null ? List.<AdminPoolPin>of() : snap.pools();
        for (int i = 0; i < pools.size(); i++) {
            if (i > 0) sb.append(",");
            var p = pools.get(i);
            sb.append("{")
                .append("\"pool\":\"").append(escapeJson(p.pool())).append("\",")
                .append("\"name\":\"").append(escapeJson(p.name())).append("\",")
                .append("\"settlement\":").append(p.settlement()).append(",")
                .append("\"world\":").append(p.world() == null ? "null" : "\"" + escapeJson(p.world()) + "\"").append(",")
                .append("\"x\":").append(p.x() == null ? "null" : p.x()).append(",")
                .append("\"y\":").append(p.y() == null ? "null" : p.y()).append(",")
                .append("\"z\":").append(p.z() == null ? "null" : p.z()).append(",")
                .append("\"biomeLabel\":\"").append(escapeJson(p.biomeLabel())).append("\",")
                .append("\"resting\":").append(p.resting()).append(",")
                .append("\"openOrders\":").append(p.openOrders()).append(",")
                .append("\"openPersonal\":").append(p.openPersonal()).append(",")
                .append("\"activeWorkers3d\":").append(p.activeWorkers3d()).append(",")
                .append("\"sinkItems\":").append(p.sinkItems()).append(",")
                .append("\"consumedItems\":").append(p.consumedItems()).append(",")
                .append("\"projectConsumed\":").append(p.projectConsumed()).append(",")
                .append("\"activeTranscriptions\":").append(p.activeTranscriptions()).append(",")
                .append("\"readyTranscriptions\":").append(p.readyTranscriptions()).append(",")
                .append("\"claimedTranscriptions\":").append(p.claimedTranscriptions()).append(",")
                .append("\"completedBatches\":").append(p.completedBatches()).append(",")
                .append("\"stock\":[");
            appendStockList(sb, p.stock());
            sb.append("],\"consumed24h\":[");
            appendStockList(sb, p.consumed24h());
            sb.append("]}");
        }
        sb.append("]}\n");
        return sb.toString();
    }

    private static void appendStockList(StringBuilder sb, List<StockPin> list) {
        if (list == null) return;
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(",");
            var s = list.get(i);
            sb.append("{\"item\":\"").append(escapeJson(s.item())).append("\",")
                .append("\"itemUk\":\"").append(escapeJson(s.itemUk())).append("\",")
                .append("\"qty\":").append(s.qty()).append(",")
                .append("\"cap\":").append(s.cap()).append("}");
        }
    }

    static int syncMarkers(List<VillagePin> pins, Logger logger) {
        if (pins == null || pins.isEmpty()) return 0;
        var bmPlugin = Bukkit.getPluginManager().getPlugin("BlueMap");
        if (bmPlugin == null || !bmPlugin.isEnabled()) return 0;

        try {
            ClassLoader cl = bmPlugin.getClass().getClassLoader();
            Class<?> apiClass = Class.forName("de.bluecolored.bluemap.api.BlueMapAPI", true, cl);
            Optional<?> apiOpt = (Optional<?>) apiClass.getMethod("getInstance").invoke(null);
            if (apiOpt.isEmpty()) return 0;
            Object api = apiOpt.get();

            Map<UUID, List<Map.Entry<Coords, VillagePin>>> byWorld = new LinkedHashMap<>();
            for (var pin : pins) {
                Coords coords = decodePool(pin.pool());
                if (coords == null) continue;
                byWorld.computeIfAbsent(coords.worldId(), k -> new ArrayList<>())
                    .add(Map.entry(coords, pin));
            }

            Class<?> markerSetClass = Class.forName("de.bluecolored.bluemap.api.markers.MarkerSet", true, cl);
            Constructor<?> msCtor = markerSetClass.getConstructor(String.class);
            Class<?> poiClass = Class.forName("de.bluecolored.bluemap.api.markers.POIMarker", true, cl);
            Class<?> vecClass = Class.forName("com.flowpowered.math.vector.Vector3d", true, cl);
            Constructor<?> vecCtor = vecClass.getConstructor(double.class, double.class, double.class);
            Constructor<?> poiCtor = poiClass.getConstructor(String.class, vecClass);
            Method setDetail = poiClass.getMethod("setDetail", String.class);
            Method setIcon = poiClass.getMethod("setIcon", String.class, int.class, int.class);
            Class<?> markerInterface = Class.forName("de.bluecolored.bluemap.api.markers.Marker", true, cl);
            Method putMarker = markerSetClass.getMethod("put", String.class, markerInterface);
            Method getWorld = apiClass.getMethod("getWorld", Object.class);
            Class<?> bmWorldClass = Class.forName("de.bluecolored.bluemap.api.BlueMapWorld", true, cl);
            Method getMaps = bmWorldClass.getMethod("getMaps");

            int totalPlaced = 0;
            for (var entry : byWorld.entrySet()) {
                World world = Bukkit.getWorld(entry.getKey());
                if (world == null) continue;
                Optional<?> bmWorldOpt = (Optional<?>) getWorld.invoke(api, world.getUID());
                if (bmWorldOpt.isEmpty()) {
                    bmWorldOpt = (Optional<?>) getWorld.invoke(api, world.getName());
                }
                if (bmWorldOpt.isEmpty()) continue;

                Object markerSet = msCtor.newInstance(MARKER_SET_LABEL);

                for (var item : entry.getValue()) {
                    Coords c = item.getKey();
                    VillagePin pin = item.getValue();
                    int y = pin.y() != null ? pin.y()
                        : (world.isChunkLoaded(c.blockX() >> 4, c.blockZ() >> 4)
                            ? world.getHighestBlockYAt(c.blockX(), c.blockZ(), HeightMap.MOTION_BLOCKING_NO_LEAVES) + 2
                            : 72);
                    int x = pin.x() != null ? pin.x() : c.blockX();
                    int z = pin.z() != null ? pin.z() : c.blockZ();
                    Object pos = vecCtor.newInstance(x + 0.5, (double) y, z + 0.5);

                    Object marker = poiCtor.newInstance(pin.name(), pos);
                    setDetail.invoke(marker, formatDetailHtml(pin));
                    setIcon.invoke(marker, pin.iconAddress(), 16, 36);
                    putMarker.invoke(markerSet, pin.pool(), marker);
                    totalPlaced++;
                }

                Iterable<?> maps = (Iterable<?>) getMaps.invoke(bmWorldOpt.get());
                for (Object mapObj : maps) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> sets = (Map<String, Object>) mapObj.getClass().getMethod("getMarkerSets").invoke(mapObj);
                    sets.put(MARKER_SET_ID, markerSet);
                }
            }
            return totalPlaced;
        } catch (Throwable t) {
            if (logger != null) {
                logger.log(Level.WARNING, "[BlueMapVillages] Не вдалося оновити маркери сіл: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            return 0;
        }
    }
}
