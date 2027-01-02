package ua.grigo.charters.orders;

/**
 * Configuration and pure math for automatic inter-village cargo hauls ({@code DELIVER}),
 * unstackable cargo bales, distance premiums, and the «Налагоджений торговий шлях» bonus.
 */
record HaulConfig(
    boolean enabled,
    int minBatch,
    int maxBatch,
    int baleSize,
    boolean balesEnabled,
    int surplusThresholdPercent,
    int deficitThresholdPercent,
    long cooldownSeconds,
    int routesPerVillage,
    int hours,
    int maxDistance,
    int establishedThreshold,
    int establishedRewardBonusPercent,
    int establishedBatchBonusPercent,
    int establishedServiceDiscountPercent,
    int distanceBonusPer100Blocks,
    int maxDistanceBonusPercent
) {
    HaulConfig {
        minBatch = Math.max(1, minBatch);
        maxBatch = Math.max(minBatch, maxBatch);
        baleSize = Math.max(1, baleSize);
        surplusThresholdPercent = Math.clamp(surplusThresholdPercent, 1, 100);
        deficitThresholdPercent = Math.clamp(deficitThresholdPercent, 0, 99);
        cooldownSeconds = Math.max(0, cooldownSeconds);
        routesPerVillage = Math.max(0, routesPerVillage);
        hours = Math.max(1, hours);
        maxDistance = Math.max(48, maxDistance);
        establishedThreshold = Math.max(1, establishedThreshold);
        establishedRewardBonusPercent = Math.max(0, establishedRewardBonusPercent);
        establishedBatchBonusPercent = Math.max(0, establishedBatchBonusPercent);
        establishedServiceDiscountPercent = Math.clamp(establishedServiceDiscountPercent, 0, 80);
        distanceBonusPer100Blocks = Math.max(0, distanceBonusPer100Blocks);
        maxDistanceBonusPercent = Math.max(0, maxDistanceBonusPercent);
    }

    static final HaulConfig NONE = new HaulConfig(
        false, 64, 64, 64, false, 70, 40, 0, 0, 48, 4096, 3, 0, 0, 0, 0, 0);

    static final HaulConfig DEFAULT = new HaulConfig(
        true, 256, 640, 64, true, 70, 40, 86400, 2, 60, 4096, 3, 25, 25, 15, 10, 60);

    /** Symmetric canonical key for village pair {@code A ↔ B}. */
    static String pairKey(String poolA, String poolB) {
        String a = poolA == null ? "" : poolA;
        String b = poolB == null ? "" : poolB;
        return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
    }

    /** Distance multiplier (1.0 .. 1.0 + maxDistanceBonusPercent/100). */
    double distanceMultiplier(double blocks) {
        if (distanceBonusPer100Blocks <= 0 || blocks <= 0) return 1.0;
        double bonusPct = Math.min(maxDistanceBonusPercent, (blocks / 100.0) * distanceBonusPer100Blocks);
        return 1.0 + (bonusPct / 100.0);
    }

    /** Calculates cargo batch size clamped to [minBatch, maxBatch] and rounded down to baleSize when enabled. */
    int batchSize(long availableSurplus, long spaceNeeded, boolean established) {
        long target = established
            ? (long) Math.round(minBatch * (1.0 + establishedBatchBonusPercent / 100.0))
            : minBatch;
        long max = established
            ? (long) Math.round(maxBatch * (1.0 + establishedBatchBonusPercent / 100.0))
            : maxBatch;
        long raw = Math.min(Math.min(availableSurplus, spaceNeeded), Math.max(target, max));
        if (raw < minBatch) return 0;
        if (balesEnabled && baleSize > 1) {
            long bales = raw / baleSize;
            return bales < 1 ? 0 : (int) Math.min(max, bales * baleSize);
        }
        return (int) Math.min(max, raw);
    }

    /** Number of unstackable cargo bales needed to carry {@code units}. */
    int baleCount(int units) {
        if (units <= 0) return 0;
        return (units + baleSize - 1) / baleSize;
    }

    /** Computes total freight reward with distance bonus and optional established-route bonus. */
    int rewardFor(int baseFreight, double distanceBlocks, boolean established) {
        if (baseFreight <= 0) return 0;
        double total = baseFreight * distanceMultiplier(distanceBlocks);
        if (established) total *= (1.0 + establishedRewardBonusPercent / 100.0);
        return Math.max(1, (int) Math.round(total));
    }

    /** Discounted emerald price for a village with at least one established trade route. */
    int discountedServicePrice(int basePrice, boolean hasEstablishedRoute) {
        if (!hasEstablishedRoute || establishedServiceDiscountPercent <= 0 || basePrice <= 1) return basePrice;
        return Math.max(1, (int) Math.round(basePrice * (100 - establishedServiceDiscountPercent) / 100.0));
    }
}
