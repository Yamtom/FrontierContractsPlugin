package ua.grigo.charters.orders;

import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Estimates are in base value units, independent of the village's current exchange rates. */
record ItemValues(Map<String,Integer> units) {
    ItemValues { units=Map.copyOf(units); }

    Integer unit(String material) {
        return units.get(material);
    }

    long estimateStage(Project.Stage stage) {
        return estimate(List.of(stage));
    }

    long estimate(Iterable<Project.Stage> stages) {
        long sum=0;
        for (var stage:stages) {
            for (var item:stage.needs().entrySet()) {
                Integer unit=units.get(item.getKey());
                if (unit==null) return -1;
                sum+=(long)unit*item.getValue();
            }
        }
        return sum;
    }

    List<String> missing(Iterable<Project.Stage> stages) {
        var absent=new TreeSet<String>();
        for (var stage:stages) {
            for (var key:stage.needs().keySet()) {
                if (!units.containsKey(key)) absent.add(key);
            }
        }
        return List.copyOf(absent);
    }

    int emeraldUnits() {
        return units.getOrDefault("EMERALD",16);
    }

    long emeraldEquivalent(long valueUnits) {
        return valueUnits<=0?0:Math.max(1,Math.round((double)valueUnits/emeraldUnits()));
    }
}
