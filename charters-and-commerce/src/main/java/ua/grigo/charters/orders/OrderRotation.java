package ua.grigo.charters.orders;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

record OrderRotation(String pool, int slots, List<Candidate> candidates, Income income, long staleSeconds) {
    /** What a settlement produces on its own, once per period and only up to the cap. */
    record Income(long periodSeconds, Map<String,Stock> items) {}
    record Stock(int amount, int cap) {}
    OrderRotation(String pool, int slots, List<Candidate> candidates) {
        this(pool,slots,candidates,new Income(0,Map.of()),0);
    }
    record Candidate(String id, Spec spec, int desiredStock) {}
    private record Ranked(Candidate candidate, double shortage, long lastOrder) {}

    void refillSettlements(OrderStore store) throws SQLException {
        if (candidates.isEmpty()) return;
        if (!income.items().isEmpty()) {
            var pools = new LinkedHashSet<>(store.settlements());
            pools.add(pool);
            for (String each : pools) store.income(each,income);
        }
        refill(store);
        for (String settlement : store.fundedSettlements()) {
            if (!settlement.equals(pool)) refillPool(store,settlement);
        }
    }

    // Runs in the same SQLite transaction as expiry and publication.
    void refill(OrderStore store) throws SQLException {
        refillPool(store,pool);
    }

    void refillPool(OrderStore store,String pool) throws SQLException {
        if (candidates.isEmpty()) return;
        replaceStale(store,pool);
        long free = slots - store.activeRotationCount(pool);
        if (free <= 0) return;
        List<Ranked> ranked = new ArrayList<>();
        for (var candidate : candidates) {
            long last = store.lastRotationOrder(pool, candidate.id());
            if (last != 0 && store.order(last).state().equals("OPEN")) continue;
            long stock = store.quantity(OrderStore.fund(pool), candidate.spec().itemKey());
            double shortage = 1.0 - (double)stock / candidate.desiredStock();
            ranked.add(new Ranked(candidate, shortage, last));
        }
        ranked.sort(ORDER);
        for (var entry : ranked) {
            var candidate = entry.candidate();
            var spec = candidate.spec();
            long budget = store.quantity(OrderStore.fund(pool), spec.reward());
            var affordable = affordableBatch(spec,budget);
            if (affordable == null) continue;
            store.publishRotating(pool, candidate.id(), affordable);
            if (--free == 0) break;
        }
    }

    private static final Comparator<Ranked> ORDER = Comparator.comparingDouble(Ranked::shortage).reversed()
        .thenComparingLong(Ranked::lastOrder).thenComparing(r -> r.candidate().id());

    /** A card nobody has contributed to makes way, but only when another one can take its place. */
    private void replaceStale(OrderStore store,String pool) throws SQLException {
        if (staleSeconds <= 0) return;
        for (var stale : store.untouchedRotation(pool,staleSeconds)) {
            List<Ranked> others = new ArrayList<>();
            for (var candidate : candidates) {
                long last = store.lastRotationOrder(pool, candidate.id());
                if (last != 0 && store.order(last).state().equals("OPEN")) continue;
                long stock = store.quantity(OrderStore.fund(pool), candidate.spec().itemKey());
                others.add(new Ranked(candidate, 1.0 - (double)stock / candidate.desiredStock(), last));
            }
            others.sort(ORDER);
            for (var other : others) {
                var spec = other.candidate().spec();
                long budget = store.quantity(OrderStore.fund(pool), spec.reward());
                // Closing the stale card returns its reserve first.
                if (spec.reward().equals(stale.spec().reward())) budget += stale.spec().amount();
                var affordable = affordableBatch(spec,budget);
                if (affordable == null) continue;
                store.cancel(stale.id());
                store.publishRotating(pool, other.candidate().id(), affordable);
                break;
            }
        }
    }

    private static Spec affordableBatch(Spec spec, long budget) {
        if (budget >= spec.amount()) return spec;
        int a = spec.goal(), b = spec.amount();
        while (b != 0) {
            int remainder = a % b;
            a = b;
            b = remainder;
        }
        int rewardPerLot = spec.amount()/a;
        int lots = (int)(budget/rewardPerLot);
        if (lots == 0) return null;
        return new Spec(spec.title(),spec.kind(),spec.target(),spec.origin(),spec.destination(),
            (spec.goal()/a)*lots,spec.reward(),rewardPerLot*lots,spec.hours());
    }
}
