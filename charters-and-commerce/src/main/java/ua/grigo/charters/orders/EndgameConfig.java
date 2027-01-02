package ua.grigo.charters.orders;

import java.util.List;
import java.util.Map;

/**
 * Late-game progression settings unlocked by defeating the Ender Dragon and building the Town Hall
 * and fortifications.
 */
record EndgameConfig(
    boolean requireDragon,
    String milestoneKey,
    List<TierEstimate> repeatableTiers,
    List<OrderRotation.Candidate> civicOrders,
    List<OrderRotation.Candidate> dragonOrders,
    Map<String, Integer> fortificationUpkeep
) {
    record TierEstimate(String id, String title, int tier, Map<String, Integer> needs, int rewardEmeralds) {
        TierEstimate {
            id = id == null ? "" : id.trim();
            title = (title == null || title.isBlank()) ? id : title.trim();
            tier = Math.clamp(tier, 1, 5);
            needs = needs == null ? Map.of() : Map.copyOf(needs);
            rewardEmeralds = Math.max(1, rewardEmeralds);
        }
    }

    EndgameConfig {
        milestoneKey = (milestoneKey == null || milestoneKey.isBlank()) ? "ender_dragon" : milestoneKey.trim();
        repeatableTiers = repeatableTiers == null ? List.of() : List.copyOf(repeatableTiers);
        civicOrders = civicOrders == null ? List.of() : List.copyOf(civicOrders);
        dragonOrders = dragonOrders == null ? List.of() : List.copyOf(dragonOrders);
        fortificationUpkeep = fortificationUpkeep == null ? Map.of() : Map.copyOf(fortificationUpkeep);
    }

    static final String DEFAULT_MILESTONE = "ender_dragon";
    static final EndgameConfig NONE = new EndgameConfig(true, DEFAULT_MILESTONE, List.of(), List.of(), List.of(), Map.of());

    boolean dragonUnlocked(boolean hasMilestone) {
        return !requireDragon || hasMilestone;
    }
}
