package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class ProjectSiteGuardTest {

    private static List<ProjectSiteGuard.Cell> flatGrassPlot(int y) {
        var cells = new ArrayList<ProjectSiteGuard.Cell>(9);
        for (int i = 0; i < 9; i++) {
            cells.add(new ProjectSiteGuard.Cell(y, "GRASS_BLOCK", List.of("AIR", "AIR", "AIR"), false));
        }
        return cells;
    }

    @Test void acceptsFlatNaturalPlotAndFlora() {
        var cells = flatGrassPlot(64);
        cells.set(0, new ProjectSiteGuard.Cell(65, "DIRT", List.of("SHORT_GRASS", "AIR", "AIR"), false));
        cells.set(4, new ProjectSiteGuard.Cell(64, "minecraft:sand", List.of("POPPY", "AIR", "AIR"), false));
        cells.set(8, new ProjectSiteGuard.Cell(64, "GRASS_BLOCK", List.of("SNOW", "AIR", "AIR"), false));
        assertTrue(ProjectSiteGuard.evaluatePlot(cells).safe());
    }

    @Test void rejectsPlayerPlacedOrManMadeBlocks() {
        for (String bad : List.of("OAK_PLANKS", "COBBLESTONE", "CHEST", "TORCH", "DIRT_PATH", "FARMLAND", "OAK_FENCE", "OAK_SIGN")) {
            var abovePlot = flatGrassPlot(64);
            abovePlot.set(2, new ProjectSiteGuard.Cell(64, "GRASS_BLOCK", List.of(bad, "AIR", "AIR"), false));
            var resAbove = ProjectSiteGuard.evaluatePlot(abovePlot);
            assertFalse(resAbove.safe(), "must reject above block: " + bad);

            var groundPlot = flatGrassPlot(64);
            groundPlot.set(3, new ProjectSiteGuard.Cell(64, bad, List.of("AIR", "AIR", "AIR"), false));
            var resGround = ProjectSiteGuard.evaluatePlot(groundPlot);
            assertFalse(resGround.safe(), "must reject ground block: " + bad);
        }
    }

    @Test void rejectsSteepTerrainWaterLavaAndTileEntities() {
        var steep = flatGrassPlot(64);
        steep.set(0, new ProjectSiteGuard.Cell(66, "GRASS_BLOCK", List.of("AIR", "AIR", "AIR"), false));
        assertFalse(ProjectSiteGuard.evaluatePlot(steep).safe());
        assertTrue(ProjectSiteGuard.evaluatePlot(steep).reasonUk().contains("рельєф"));

        var water = flatGrassPlot(64);
        water.set(4, new ProjectSiteGuard.Cell(64, "WATER", List.of("AIR", "AIR", "AIR"), false));
        assertFalse(ProjectSiteGuard.evaluatePlot(water).safe());

        var lava = flatGrassPlot(64);
        lava.set(4, new ProjectSiteGuard.Cell(64, "LAVA", List.of("AIR", "AIR", "AIR"), false));
        assertFalse(ProjectSiteGuard.evaluatePlot(lava).safe());

        var tile = flatGrassPlot(64);
        tile.set(5, new ProjectSiteGuard.Cell(64, "GRASS_BLOCK", List.of("AIR", "AIR", "AIR"), true));
        assertFalse(ProjectSiteGuard.evaluatePlot(tile).safe());

        assertFalse(ProjectSiteGuard.evaluatePlot(List.of()).safe());
    }

    @Test void acceptsOneStepButNotTwo() {
        var step = flatGrassPlot(64);
        step.set(0, new ProjectSiteGuard.Cell(63, "GRASS_BLOCK", List.of("AIR", "AIR", "AIR", "AIR"), false));
        assertTrue(ProjectSiteGuard.evaluatePlot(step).safe());
        step.set(0, new ProjectSiteGuard.Cell(62, "GRASS_BLOCK", List.of("AIR", "AIR", "AIR", "AIR"), false));
        assertEquals("нерівний рельєф (перепад 2 бл.)", ProjectSiteGuard.evaluatePlot(step).reasonUk());
    }

    @Test void plainDirtLaidByAPlayerCountsOnceCoreProtectRemembersIt() {
        var plot = flatGrassPlot(64);
        plot.set(4, new ProjectSiteGuard.Cell(64, "DIRT", List.of("AIR"), List.of(), false, false));
        assertTrue(ProjectSiteGuard.evaluatePlot(plot).safe());
        plot.set(4, new ProjectSiteGuard.Cell(64, "DIRT", List.of("AIR"), List.of(), false, true));
        assertEquals("тут змінював блоки гравець", ProjectSiteGuard.evaluatePlot(plot).reasonUk());
    }

    @Test void keepsOneBlockAwayFromOtherBuildings() {
        var nature = new ProjectSiteGuard.Cell(70, "OAK_LEAVES", List.of("WATER", "GRASS_BLOCK", "CACTUS", "AIR"), List.of("STONE"), false, false);
        assertTrue(ProjectSiteGuard.evaluateSurroundings(List.of(nature)).safe(), "a tree, a pond or a slope next to it is fine");
        for (String bad : List.of("DIRT_PATH", "FARMLAND", "OAK_DOOR", "COBBLESTONE", "IRON_BARS", "COPPER_CHAIN", "CANDLE",
                "POTTED_POPPY", "REDSTONE_TORCH", "REDSTONE_LAMP", "COPPER_LANTERN", "SMOOTH_SANDSTONE", "SMOOTH_RED_SANDSTONE",
                "OAK_LOG", "SPRUCE_WOOD", "PACKED_ICE", "BLUE_ICE", "ORANGE_GLAZED_TERRACOTTA", "PINK_TERRACOTTA", "STONE_BRICKS", "BEEHIVE")) {
            assertFalse(ProjectSiteGuard.evaluateSurroundings(List.of(nature,
                new ProjectSiteGuard.Cell(64, bad, List.of("AIR"), false))).safe(), bad);
            assertFalse(ProjectSiteGuard.evaluateSurroundings(List.of(
                new ProjectSiteGuard.Cell(70, "OAK_LEAVES", List.of("AIR", bad), false))).safe(), bad + " under a tree");
            assertFalse(ProjectSiteGuard.evaluateSurroundings(List.of(
                new ProjectSiteGuard.Cell(70, "OAK_LEAVES", List.of("AIR"), List.of(bad), false, false))).safe(), bad + " one step down under a tree");
        }
        for (String wall : List.of("STONE", "SANDSTONE", "TERRACOTTA", "ORANGE_TERRACOTTA", "SNOW_BLOCK", "DEEPSLATE")) {
            assertTrue(ProjectSiteGuard.evaluateSurroundings(List.of(new ProjectSiteGuard.Cell(64, wall, List.of("AIR", "AIR", "AIR", "AIR"), List.of(wall, wall), false, false))).safe(), wall + " lawn");
            assertFalse(ProjectSiteGuard.evaluateSurroundings(List.of(new ProjectSiteGuard.Cell(66, wall, List.of(wall, wall), false))).safe(), wall + " wall");
        }
        assertFalse(ProjectSiteGuard.evaluateSurroundings(List.of(new ProjectSiteGuard.Cell(64, "STONE", List.of(), true))).safe());
        assertFalse(ProjectSiteGuard.evaluateSurroundings(List.of(new ProjectSiteGuard.Cell(64, "STONE", List.of(), List.of(), false, true))).safe());
    }

    @Test void aRoofIsNotGround() {
        var roof = flatGrassPlot(70);
        for (String below : List.of("AIR", "OAK_PLANKS", "SMOOTH_SANDSTONE", "SPRUCE_LOG", "WATER")) {
            roof.set(8, new ProjectSiteGuard.Cell(70, "STONE", List.of("AIR"), List.of("STONE", below, "DIRT"), false, false));
            assertFalse(ProjectSiteGuard.evaluatePlot(roof).safe(), below);
        }
        roof.set(8, new ProjectSiteGuard.Cell(70, "STONE", List.of("AIR"), List.of("DEEPSLATE_IRON_ORE", "CALCITE", "DIRT"), false, false));
        assertTrue(ProjectSiteGuard.evaluatePlot(roof).safe());
        // Houses of snowy villages have such roofs, and whole villages of Terralith stand on such ground.
        roof.set(8, new ProjectSiteGuard.Cell(70, "SNOW_BLOCK", List.of("SNOW"), List.of("DIRT", "SNOW_BLOCK", "AIR"), false, false));
        assertFalse(ProjectSiteGuard.evaluatePlot(roof).safe());
        roof.set(8, new ProjectSiteGuard.Cell(70, "SNOW_BLOCK", List.of("SNOW"), List.of("DIRT", "SNOW_BLOCK", "SNOW_BLOCK"), false, false));
        assertTrue(ProjectSiteGuard.evaluatePlot(roof).safe());
    }

    /** The plugin builds on its own and in one place only, so that this class is enough to know what it may touch. */
    @Test void onlyThePlacerChangesBlocksAndNoOtherBuilderIsInvolved() throws Exception {
        try (var files = Files.walk(Path.of("src/main"))) {
            for (var file : files.filter(f -> f.toString().matches(".*\\.(java|yml)")).toList()) {
                String text = Files.readString(file);
                // The map page finds its administrator's token in that plugin's folder; nothing else may name it.
                if (!file.endsWith("BlueMapVillages.java")) assertFalse(text.contains("YMCAdventure"), file + " must not use YMCAdventure");
                // Starting spark's own recording is the only command the plugin ever runs; SparkControlTest checks its text.
                if (file.endsWith("SparkRecorder.java")) text = text.replace("Bukkit.dispatchCommand(listener,rules.command());", "");
                assertFalse(text.contains("me.yamtom") || Pattern.compile("\\.(dispatchCommand|performCommand)\\(").matcher(text).find(),
                    file + " must not hand building over to another plugin");
                if (!file.endsWith("ProjectSitePlacer.java"))
                    assertFalse(Pattern.compile("\\.(setType|setBlockData|setBlock|breakNaturally|generateTree|createExplosion)\\(").matcher(text).find(),
                        file + " must leave changing blocks to ProjectSitePlacer");
            }
        }
    }
}
