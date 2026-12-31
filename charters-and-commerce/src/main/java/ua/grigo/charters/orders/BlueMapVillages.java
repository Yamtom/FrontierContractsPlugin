package ua.grigo.charters.orders;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.World;

/**
 * Безпечний reflection-хук для шару BlueMap «Відкриті села».
 * Показує виключно відкриті гравцями села ({@code store.settlements()}), без спойлерів
 * і без форс-завантаження чанків.
 */
final class BlueMapVillages {

    static final String MARKER_SET_ID = "charters_villages";
    static final String MARKER_SET_LABEL = "Відкриті села";

    record Coords(UUID worldId, int blockX, int blockZ) {}

    record VillagePin(String pool, String name, String biomeLabel,
                      String schoolTitle, String schoolSummary,
                      int booksUsed, int booksMax, String granaryStatus, boolean granaryDone) {
        String iconAddress() {
            return granaryDone ? "assets/ymc-village-granary.svg" : "assets/ymc-village.svg";
        }
    }

    private BlueMapVillages() {}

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
            return new Coords(worldId, chunkX * 16 + 32, chunkZ * 16 + 32);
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

    static String formatDetailHtml(VillagePin pin) {
        var sb = new StringBuilder();
        sb.append("<b>").append(escapeHtml(pin.name())).append("</b>");
        if (pin.biomeLabel() != null && !pin.biomeLabel().isBlank()) {
            sb.append("<br>Біом: ").append(escapeHtml(pin.biomeLabel()));
        }
        if (pin.schoolTitle() != null && !pin.schoolTitle().isBlank()) {
            sb.append("<br>Скрипторій: ").append(escapeHtml(pin.schoolTitle()));
            if (pin.schoolSummary() != null && !pin.schoolSummary().isBlank()) {
                sb.append(" <i>(").append(escapeHtml(pin.schoolSummary())).append(")</i>");
            }
            if (pin.booksMax() > 0) {
                sb.append("<br>Книг у каталозі: ").append(pin.booksUsed()).append("/").append(pin.booksMax());
            }
        } else if (pin.booksMax() > 0) {
            sb.append("<br>Скрипторій: ").append(pin.booksUsed()).append("/").append(pin.booksMax()).append(" книг");
        }
        if (pin.granaryStatus() != null && !pin.granaryStatus().isBlank()) {
            sb.append("<br>Комора: ").append(escapeHtml(pin.granaryStatus()));
        }
        return sb.toString();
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
                    int y = world.isChunkLoaded(c.blockX() >> 4, c.blockZ() >> 4)
                        ? world.getHighestBlockYAt(c.blockX(), c.blockZ(), HeightMap.MOTION_BLOCKING_NO_LEAVES) + 2
                        : 72;
                    Object pos = vecCtor.newInstance(c.blockX() + 0.5, (double) y, c.blockZ() + 0.5);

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
