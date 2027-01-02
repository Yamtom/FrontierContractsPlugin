package ua.grigo.charters.orders;

import java.util.Map;
import java.util.OptionalLong;

/**
 * What items are worth next to each other, one cobblestone being 1. It only prices the estimate of a project; card
 * rewards keep their own rates.
 */
record Values(Map<String,Integer> table) {
    static final Values NONE=new Values(Map.of());

    /** Empty when the table lacks any of the items: half an estimate would mislead. */
    OptionalLong worth(Map<String,Integer> items) {
        long sum=0;
        for (var item:items.entrySet()) {
            var one=table.get(item.getKey());
            if (one==null) return OptionalLong.empty();
            sum+=(long)one*item.getValue();
        }
        return OptionalLong.of(sum);
    }

    /** All stages of a project, starting with the one given. */
    OptionalLong estimate(Project project,int fromStage) {
        long sum=0;
        for (int i=fromStage;i<project.stages().size();i++) {
            var stage=worth(project.stages().get(i).needs());
            if (stage.isEmpty()) return stage;
            sum+=stage.getAsLong();
        }
        return OptionalLong.of(sum);
    }
}
