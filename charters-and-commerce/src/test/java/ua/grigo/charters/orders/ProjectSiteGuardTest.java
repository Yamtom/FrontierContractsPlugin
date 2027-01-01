package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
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
        cells.set(8, new ProjectSiteGuard.Cell(64, "SNOW_BLOCK", List.of("SNOW", "AIR", "AIR"), false));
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
        steep.set(0, new ProjectSiteGuard.Cell(68, "GRASS_BLOCK", List.of("AIR", "AIR", "AIR"), false));
        assertTrue(ProjectSiteGuard.evaluatePlot(steep).safe());
        steep.set(0, new ProjectSiteGuard.Cell(69, "GRASS_BLOCK", List.of("AIR", "AIR", "AIR"), false));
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

    @Test void playerHistoryProtectsNaturalLookingColumnsAndIgnoresSystemEdits() {
        var cells = flatGrassPlot(64);
        cells.set(0, new ProjectSiteGuard.Cell(64, "DIRT", List.of("AIR"), false, true));
        assertFalse(ProjectSiteGuard.evaluatePlot(cells).safe());
        assertEquals(ProjectSiteGuard.History.EDITED,
            ProjectSiteGuard.historyResult(List.<String[]>of(new String[]{"0", "Builder"})));
        assertEquals(ProjectSiteGuard.History.CLEAR,
            ProjectSiteGuard.historyResult(List.<String[]>of(new String[]{"0", "#water"})));
        assertEquals(ProjectSiteGuard.History.UNAVAILABLE, ProjectSiteGuard.historyResult(null));
    }
}
