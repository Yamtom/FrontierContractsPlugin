package ua.grigo.charters.orders;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

record OrderRotation(String pool, int slots, List<Candidate> candidates, Income income, long staleSeconds) {
    /** What a settlement produces on its own, once per period and only up to the cap. */
    record Income(long periodSeconds, Map<String,Stock> items) {}
    record Stock(int amount, int cap) {}
    record SpecialItem(String title, String target, int goal) {}
    /** Lists are indexed by rank, the first entry for the first rank; a short list repeats its last entry. */
    record Personal(long everySeconds, List<Integer> sizes, List<Integer> bonusPercent,
                    int specialRank, long specialEverySeconds, String specialReward, List<Integer> specialAmounts,
                    int reservePercent, List<SpecialItem> specialItems) {
        Personal(long everySeconds, List<Integer> sizes, List<Integer> bonusPercent,
                 int specialRank, long specialEverySeconds, String specialReward, List<Integer> specialAmounts,
                 int reservePercent) {
            this(everySeconds, sizes, bonusPercent, specialRank, specialEverySeconds, specialReward, specialAmounts,
                reservePercent, List.of());
        }
        static final Personal NONE = new Personal(0,List.of(),List.of(),0,0,"",List.of(),0,List.of());
        private static int at(List<Integer> list,int rank) { return list.get(Math.min(rank,list.size())-1); }
    }

    static boolean isVillagePool(String pool) {
        return pool != null && pool.startsWith("v-");
    }

    record Offer(boolean special, Spec spec) {}

    /** Quotes only. Viewing a board leaves balances and cooldowns alone. */
    List<Offer> personalOffers(OrderStore store,String pool,String actor,Personal rules) throws SQLException {
        if (!isVillagePool(pool)) return List.of();
        int rank = store.rankIndex(pool,actor);
        if (rank < 1 || rules.sizes().isEmpty() || candidates.isEmpty()) return List.of();
        var offers=new ArrayList<Offer>(2);
        int hours = (int)Math.max(1,rules.everySeconds()/3600);
        int size = Personal.at(rules.sizes(),rank);
        var wanted = new ArrayList<>(candidates);
        var shortage = new HashMap<String,Double>();
        for (var c : candidates) shortage.put(c.id(), 1.0 - (double)store.quantity(OrderStore.fund(pool),c.spec().itemKey()) / c.desiredStock());
        wanted.sort(Comparator.<Candidate>comparingDouble(c -> shortage.get(c.id())).reversed().thenComparing(Candidate::id));
        if (!store.askedRecently(pool,actor,false,rules.everySeconds())) {
            offer: for (int goal = size; goal >= 8; goal /= 2) for (var c : wanted) {
                var spec = c.spec();
                int bonus = shortage.get(c.id())>=0.75 ? Personal.at(rules.bonusPercent(),rank) : 0;
                int amount = (int)((long)goal*spec.amount()*(100+bonus)/(spec.goal()*100L));
                if (amount < 1 || amount > store.personalBudget(pool,spec.reward(),rules.reservePercent())) continue;
                offers.add(new Offer(false,new Spec("Особисте: "+spec.title(),spec.kind(),spec.target(),
                    spec.origin(),spec.destination(),goal,spec.reward(),amount,hours)));
                break offer;
            }
        }
        if (rank < rules.specialRank() || rules.specialAmounts().isEmpty()) return offers;
        int amount = Personal.at(rules.specialAmounts(),rank);
        if (amount < 1 || store.askedRecently(pool,actor,true,rules.specialEverySeconds())) return offers;
        if (!rules.specialItems().isEmpty()) {
            long count = store.specialCount(pool, actor);
            var item = rules.specialItems().get((int) Math.floorMod(count, rules.specialItems().size()));
            int scale = Math.max(1, rank - rules.specialRank() + 1);
            offers.add(new Offer(true, new Spec("Прохання старости: " + item.title(), Spec.Kind.SUPPLY,
                item.target(), "", "", item.goal() * scale, rules.specialReward(), amount, hours)));
        } else {
            var spec = wanted.getFirst().spec();
            offers.add(new Offer(true,new Spec("Прохання старости: "+spec.title(),spec.kind(),spec.target(),
                spec.origin(),spec.destination(),size,rules.specialReward(),amount,hours)));
        }
        return offers;
    }

    Long acceptPersonal(OrderStore store,String pool,String actor,Personal rules,Offer offer) throws SQLException {
        if (!personalOffers(store,pool,actor,rules).contains(offer)) return null;
        return store.publishPersonal(pool,actor,offer.special(),offer.spec());
    }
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
