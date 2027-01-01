package ua.grigo.charters.orders;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Де {@code Charters & Commerce} може будувати. Плагін сам веде проєкти сіл ({@code Комора}, {@code Пекарня}) і сам
 * ставить їхні споруди {@code 3×3}. Інших будівельних плагінів він не викликає й нічого їм не передає, а їхні споруди
 * для нього чужі, як і споруди гравців. Єдине місце, де плагін міняє блоки світу, — {@link ProjectSitePlacer}.
 * <p>Тут лише правила ділянки, без Bukkit, тож їх перевіряє JUnit.
 */
final class ProjectSiteGuard {

    private static final Pattern MAN_MADE = Pattern.compile(
        "_(planks|stairs|slab|door|trapdoor|fence|fence_gate|wall|bed|wool|carpet|concrete|concrete_powder|"
            + "glazed_terracotta|sign|banner|button|pressure_plate|glass|glass_pane|shulker_box|rail|bricks|"
            + "torch|lantern|lamp|bars|chain|candle)$"
            + "|^(stripped_|waxed_|polished_|chiseled_|cut_|smooth_)"
            + "|^(glass|glass_pane|bricks|cobblestone|mossy_cobblestone|farmland|dirt_path|torch|wall_torch|"
            + "soul_torch|lantern|soul_lantern|crafting_table|furnace|blast_furnace|smoker|chest|trapped_chest|"
            + "barrel|ladder|rail|scaffolding|hay_block|bookshelf|lectern|bell|iron_block|gold_block|"
            + "diamond_block|emerald_block|redstone_wire|cake|anvil|chipped_anvil|damaged_anvil|cauldron|composter|"
            + "grindstone|smithing_table|cartography_table|fletching_table|loom|stonecutter|brewing_stand|"
            + "chain|candle|flower_pot|potted_.+|end_rod|lightning_rod|note_block|target|tnt|lodestone)$"
    );

    private static final Set<String> NATURAL_GROUND = Set.of(
        "grass_block", "dirt", "coarse_dirt", "podzol", "rooted_dirt",
        "sand", "red_sand", "sandstone", "red_sandstone", "snow_block",
        "gravel", "stone", "andesite", "diorite", "granite", "tuff", "deepslate", "calcite",
        "clay", "mud", "mycelium", "moss_block"
    );

    /** Кольорова й звичайна теракота, що шарами лежить у бедлендах. Глазурована сюди не потрапляє. */
    private static final Pattern BANDS = Pattern.compile("^((white|orange|yellow|brown|red|light_gray)_)?terracotta$");

    /** Камінь, сніг чи теракота вище рівня ґрунту можуть бути й стіною, тож схил поруч буває лише з м’якого ґрунту. */
    private static final Set<String> SOIL = Set.of(
        "grass_block", "dirt", "coarse_dirt", "podzol", "rooted_dirt", "sand", "red_sand",
        "gravel", "clay", "mud", "mycelium", "moss_block"
    );

    private static final Pattern WILD = Pattern.compile(
        "_(leaves|sapling)$|^(water|ice|powder_snow|seagrass|tall_seagrass|kelp|kelp_plant|lily_pad|sugar_cane|cactus|cactus_flower|"
            + "azalea|flowering_azalea|moss_carpet|sweet_berry_bush|bamboo|bamboo_sapling|vine|glow_lichen)$");

    private static final Set<String> CLEAR_FLORA = Set.of(
        "air", "cave_air", "void_air", "short_grass", "tall_grass", "fern", "large_fern",
        "snow", "bush", "dead_bush", "short_dry_grass", "tall_dry_grass", "firefly_bush", "leaf_litter", "brown_mushroom", "red_mushroom",
        "pink_petals", "wildflowers", "dandelion", "poppy", "blue_orchid", "allium",
        "azure_bluet", "oxeye_daisy", "cornflower", "lily_of_the_valley", "sunflower",
        "lilac", "rose_bush", "peony", "red_tulip", "orange_tulip", "white_tulip", "pink_tulip"
    );

    /**
     * @param belowKeys для ділянки — блоки під ґрунтом, для смуги навколо — блоки на рівні ґрунту ділянки, де буває сходинка
     * @param edited чи змінював тут блоки гравець, за історією CoreProtect
     */
    record Cell(int groundY, String groundKey, List<String> aboveKeys, List<String> belowKeys, boolean hasTileEntity, boolean edited) {
        Cell(int groundY, String groundKey, List<String> aboveKeys, boolean hasTileEntity) {
            this(groundY, groundKey, aboveKeys, List.of(), hasTileEntity, false);
        }
    }

    record CheckResult(boolean safe, String reasonUk) {
        static final CheckResult OK = new CheckResult(true, "ok");
    }

    private ProjectSiteGuard() {}

    static String bare(String materialKey) {
        if (materialKey == null) return "";
        String lower = materialKey.toLowerCase(Locale.ROOT).trim();
        return lower.startsWith("minecraft:") ? lower.substring("minecraft:".length()) : lower;
    }

    /** Чи схожий блок на поставлений гравцем або частину рукотворної будівлі. */
    static boolean isManMade(String materialKey) {
        String key = bare(materialKey);
        if (key.isEmpty() || key.equals("moss_carpet")) return false;
        return MAN_MADE.matcher(key).find();
    }

    /** Чи придатний блок ґрунту як основа для компактної споруди {@code 3×3}. */
    static boolean isNaturalGround(String materialKey) {
        String key = bare(materialKey);
        if (key.isEmpty() || isManMade(key)) return false;
        return NATURAL_GROUND.contains(key) || BANDS.matcher(key).find();
    }

    /** Чи можна безпечно замінити блок над ґрунтом (повітря, трава, квіти, шар снігу). */
    static boolean isClearAirOrFlora(String materialKey) {
        String key = bare(materialKey);
        if (key.isEmpty() || isManMade(key)) return false;
        return CLEAR_FLORA.contains(key);
    }

    /**
     * Перевіряє зріз ділянки {@code 3×3} (9 клітинок): рівний природний ґрунт ({@code ΔY ≤ 1}),
     * жодних блоків гравця чи tile entity та чисті 3 блоки повітря/трави зверху.
     */
    static CheckResult evaluatePlot(List<Cell> cells) {
        if (cells == null || cells.size() != 9) {
            return new CheckResult(false, "неповна ділянка 3×3");
        }
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (Cell cell : cells) {
            if (cell == null) return new CheckResult(false, "порожня клітинка");
            if (cell.hasTileEntity()) return new CheckResult(false, "на ділянці є контейнер або блок-механізм");
            if (isManMade(cell.groundKey())) return new CheckResult(false, "під ногами споруда або дорога (" + bare(cell.groundKey()) + ")");
            if (cell.edited()) return new CheckResult(false, "тут змінював блоки гравець");
            if (!isNaturalGround(cell.groundKey())) return new CheckResult(false, "непридатний ґрунт (" + bare(cell.groundKey()) + ")");
            for (String below : cell.belowKeys()) {
                if (!isUnderground(below)) return new CheckResult(false, "це дах або під ділянкою порожньо (" + bare(below) + ")");
            }
            if (cell.groundY() < minY) minY = cell.groundY();
            if (cell.groundY() > maxY) maxY = cell.groundY();
            if (cell.aboveKeys() != null) {
                for (String above : cell.aboveKeys()) {
                    if (isManMade(above)) return new CheckResult(false, "на ділянці є блок гравця (" + bare(above) + ")");
                    if (!isClearAirOrFlora(above)) return new CheckResult(false, "ділянка зайнята (" + bare(above) + ")");
                }
            }
        }
        if (maxY - minY > 1) {
            return new CheckResult(false, "нерівний рельєф (перепад " + (maxY - minY) + " бл.)");
        }
        return CheckResult.OK;
    }

    static boolean isFence(String materialKey) {
        return bare(materialKey).matches(".*_(fence|fence_gate|wall)");
    }

    private static CheckResult besides(String key) {
        return new CheckResult(false, "впритул споруда або дорога (" + bare(key) + ")");
    }

    /** Рослини, вода й повітря. Колоди сюди не входять: стовбур не відрізнити від стіни зрубу. */
    private static boolean isWild(String materialKey) {
        String key = bare(materialKey);
        return CLEAR_FLORA.contains(key) || WILD.matcher(key).find();
    }

    /** Чи може такий блок лежати під землею сам собою. Руд і глибинних порід забагато, щоб перелічити, тож відкидаємо зайве. */
    private static boolean isUnderground(String materialKey) {
        String key = bare(materialKey);
        return !key.isEmpty() && !isWild(key) && !isManMade(key)
            && !key.equals("lava") && !key.endsWith("_log") && !key.endsWith("_wood");
    }

    /** Смуга навколо ділянки: лише природа. Споруда не тулиться до чужої стіни, дороги чи грядки й не закриває дверей. */
    static CheckResult evaluateSurroundings(List<Cell> cells) {
        for (Cell cell : cells) {
            if (cell.hasTileEntity()) return new CheckResult(false, "впритул стоїть контейнер або блок-механізм");
            if (cell.edited()) return new CheckResult(false, "впритул змінював блоки гравець");
            if (!isNaturalGround(cell.groundKey()) && !isWild(cell.groundKey())) return besides(cell.groundKey());
            for (String level : cell.belowKeys()) {
                if (!isNaturalGround(level) && !isWild(level)) return besides(level);
            }
            for (String above : cell.aboveKeys()) {
                if (!SOIL.contains(bare(above)) && !isWild(above)) return besides(above);
            }
        }
        return CheckResult.OK;
    }
}
