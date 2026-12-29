package ua.grigo.charters.orders;

import java.util.List;
import java.util.Map;

/**
 * The building a settlement works on together. Players bring the materials through paid cards; what a stage needs is
 * kept apart from the fund and used up once the stage is complete.
 */
record Project(String title,int stockBonusPercent,List<Stage> stages) {
    record Stage(String title,Map<String,Integer> needs) {}
    static final String STOREHOUSE="storehouse";
    static final Project NONE=new Project("",0,List.of());
    boolean enabled() { return !stages.isEmpty(); }
    /** Every material of the first stages together. */
    int total(int count) { return stages.stream().limit(count).flatMap(stage->stage.needs().values().stream()).mapToInt(Integer::intValue).sum(); }
}
