package ua.grigo.charters.orders;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The one place that decides what settlements ask for. Each pass it observes a settlement (stores,
 * moods, who has been working, how its earlier requests ended), decides how many cards to show and how
 * big they are, and publishes them. It keeps no memory of its own: everything is read from the database,
 * so a restart changes nothing. All calls run inside the caller's transaction on the database thread.
 */
final class OrderEngine {
    /**
     * How the engine answers player behaviour. memory is how many finished cards of one kind it recalls;
     * crewSeconds is how far back a contribution still counts a player as working here.
     */
    record Tuning(int memory, int tempoStep, int tempoMin, int tempoMax,
                  long crewSeconds, int playersPerSlot, int maxSlots) {
        static final Tuning NONE = new Tuning(0,0,100,100,0,0,0);
    }
    record Offer(boolean special, Spec spec) {}
    /** One candidate as the engine sees it right now. */
    record Assessment(OrderRotation.Candidate candidate, long stock, int demand, double shortage,
                      int tempoPercent, VillageLife.Need need, long lastOrder, boolean open) {}
    /** Candidates come most pressing first. */
    record Reading(List<VillageLife.Mood> moods, long workers, int slots, List<Assessment> candidates) {}

    private final OrderRotation plan;
    private final Tuning tuning;

    OrderEngine(OrderRotation plan) { this(plan,Tuning.NONE); }
    OrderEngine(OrderRotation plan,Tuning tuning) { this.plan=plan; this.tuning=tuning; }

    OrderRotation plan() { return plan; }

    static boolean isVillagePool(String pool) {
        return pool != null && pool.startsWith("v-");
    }

    /** The regular pass over every known settlement. */
    void tick(OrderStore store) throws SQLException {
        if (plan.candidates().isEmpty()) return;
        if (!plan.income().items().isEmpty()) {
            var pools = new LinkedHashSet<>(store.settlements());
            pools.add(plan.pool());
            for (String each : pools) if (store.income(each,plan.income())) consume(store,each);
        }
        refill(store,plan.pool());
        for (String settlement : store.fundedSettlements()) {
            if (!settlement.equals(plan.pool())) refill(store,settlement);
        }
    }

    /** What this settlement is living through right now. */
    List<VillageLife.Mood> moods(OrderStore store,String pool) throws SQLException {
        if (!plan.life().enabled()) return List.of();
        return plan.life().moods(pool,store.time(),store.raided(pool));
    }

    Reading observe(OrderStore store,String pool) throws SQLException {
        var moods = moods(store,pool);
        long workers = tuning.crewSeconds() > 0 ? store.workers(pool,tuning.crewSeconds()) : 0;
        int slots = plan.slots();
        if (tuning.playersPerSlot() > 0 && workers > 1) {
            long extra = (workers-1) / tuning.playersPerSlot();
            slots = (int)Math.min(Math.max(plan.slots(),tuning.maxSlots()), plan.slots()+extra);
        }
        var seen = new ArrayList<Assessment>();
        for (var c : plan.candidates()) {
            var item = c.spec().itemKey();
            long stock = store.quantity(OrderStore.fund(pool),item);
            int demand = VillageLife.demand(moods,item,c.desiredStock());
            double shortage = 1.0 - (double)stock / demand;
            long last = store.lastRotationOrder(pool,c.id());
            seen.add(new Assessment(c,stock,demand,shortage,tempo(store,pool,c.id()),
                plan.life().need(moods,item,shortage),last,
                last != 0 && store.order(last).state().equals("OPEN")));
        }
        seen.sort(Comparator.<Assessment>comparingDouble(Assessment::shortage).reversed()
            .thenComparingLong(Assessment::lastOrder).thenComparing(a -> a.candidate().id()));
        return new Reading(moods,workers,slots,seen);
    }

    /** Finished cards teach the size of the next one: filled ones grow it, ignored ones shrink it. */
    private int tempo(OrderStore store,String pool,String template) throws SQLException {
        if (tuning.memory() <= 0) return 100;
        int score = 0;
        for (var past : store.outcomes(pool,template,tuning.memory())) {
            if (past.completed()) score++;
            else if (past.done() == 0) score--;
        }
        return Math.clamp(100 + score*tuning.tempoStep(), tuning.tempoMin(), tuning.tempoMax());
    }

    /** Withdraws ignored cards, then fills the free places with the most pressing requests. */
    void refill(OrderStore store,String pool) throws SQLException {
        if (plan.candidates().isEmpty()) return;
        replaceStale(store,pool);
        var reading = observe(store,pool);
        long free = reading.slots() - store.activeRotationCount(pool);
        for (var seen : reading.candidates()) {
            if (free <= 0) break;
            if (seen.open()) continue;
            var spec = seen.candidate().spec();
            var shaped = shape(spec,seen,store.quantity(OrderStore.fund(pool),spec.reward()));
            if (shaped == null) continue;
            store.publishRotating(pool,seen.candidate().id(),shaped,seen.need());
            free--;
        }
    }

    /** A card nobody has contributed to makes way, but only when another one can take its place. */
    private void replaceStale(OrderStore store,String pool) throws SQLException {
        if (plan.staleSeconds() <= 0) return;
        for (var stale : store.untouchedRotation(pool,plan.staleSeconds())) {
            for (var other : observe(store,pool).candidates()) {
                if (other.open()) continue;
                var spec = other.candidate().spec();
                long budget = store.quantity(OrderStore.fund(pool), spec.reward());
                // Closing the stale card returns its reserve first.
                if (spec.reward().equals(stale.spec().reward())) budget += stale.spec().amount();
                var shaped = shape(spec,other,budget);
                if (shaped == null) continue;
                store.cancel(stale.id());
                store.publishRotating(pool,other.candidate().id(),shaped,other.need());
                break;
            }
        }
    }

    /** After a raid the untouched cards are withdrawn so the settlement can ask for what it needs now. */
    void afterRaid(OrderStore store,String pool) throws SQLException {
        var life = plan.life();
        if (!life.enabled() || life.raid() == null) return;
        store.raid(pool,life.raidSeconds());
        for (var untouched : store.untouchedRotation(pool,0)) {
            store.cancel(untouched.id());
            // Withdrawn by the village itself, so it says nothing about what players will take on.
            store.forgetRotation(untouched.id());
        }
        refill(store,pool);
    }

    /** Once per income period a settlement uses up part of what it holds above its demand. */
    private void consume(OrderStore store,String pool) throws SQLException {
        var life = plan.life();
        if (!life.enabled() || life.surplusUsePercent() <= 0) return;
        var moods = moods(store,pool);
        for (var c : plan.candidates()) {
            var item = c.spec().itemKey();
            store.consume(pool,item,VillageLife.demand(moods,item,c.desiredStock()),life.surplusUsePercent());
        }
    }

    /**
     * Batch and deadline follow urgency and tempo. The reward is derived from the batch, then the price
     * is applied; both round down, so the configured rate is never exceeded.
     */
    private static Spec shape(Spec base,Assessment seen,long budget) {
        var need = seen.need();
        long percent = (long)need.goalPercent()*seen.tempoPercent()/100;
        int goal = (int)Math.max(1,base.goal()*percent/100);
        int amount = (int)((long)base.amount()*goal/base.goal());
        var scaled = amount < 1 ? base : new Spec(base.title(),base.kind(),base.target(),base.origin(),
            base.destination(),goal,base.reward(),amount,
            (int)Math.max(1,(long)base.hours()*need.hoursPercent()/100));
        var batch = affordableBatch(scaled,budget);
        if (batch == null || need.pricePercent() >= 100) return batch;
        return new Spec(batch.title(),batch.kind(),batch.target(),batch.origin(),batch.destination(),batch.goal(),
            batch.reward(),(int)Math.max(1,(long)batch.amount()*need.pricePercent()/100),batch.hours());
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

    /** Quotes only. Viewing a board leaves balances and cooldowns alone. */
    List<Offer> personalOffers(OrderStore store,String pool,String actor,OrderRotation.Personal rules) throws SQLException {
        if (!isVillagePool(pool)) return List.of();
        int rank = store.rankIndex(pool,actor);
        if (rank < 1 || rules.sizes().isEmpty() || plan.candidates().isEmpty()) return List.of();
        var offers=new ArrayList<Offer>(2);
        int hours = (int)Math.max(1,rules.everySeconds()/3600);
        int size = OrderRotation.Personal.at(rules.sizes(),rank);
        var wanted = new ArrayList<>(plan.candidates());
        var shortage = new HashMap<String,Double>();
        for (var seen : observe(store,pool).candidates()) shortage.put(seen.candidate().id(), seen.shortage());
        wanted.sort(Comparator.<OrderRotation.Candidate>comparingDouble(c -> shortage.get(c.id())).reversed()
            .thenComparing(OrderRotation.Candidate::id));
        if (!store.askedRecently(pool,actor,false,rules.everySeconds())) {
            offer: for (int goal = size; goal >= 8; goal /= 2) for (var c : wanted) {
                var spec = c.spec();
                int bonus = shortage.get(c.id())>=0.75 ? OrderRotation.Personal.at(rules.bonusPercent(),rank) : 0;
                int amount = (int)((long)goal*spec.amount()*(100+bonus)/(spec.goal()*100L));
                if (amount < 1 || amount > store.personalBudget(pool,spec.reward(),rules.reservePercent())) continue;
                offers.add(new Offer(false,new Spec("Особисте: "+spec.title(),spec.kind(),spec.target(),
                    spec.origin(),spec.destination(),goal,spec.reward(),amount,hours)));
                break offer;
            }
        }
        if (rank < rules.specialRank() || rules.specialAmounts().isEmpty()) return offers;
        int amount = OrderRotation.Personal.at(rules.specialAmounts(),rank);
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

    Long acceptPersonal(OrderStore store,String pool,String actor,OrderRotation.Personal rules,Offer offer) throws SQLException {
        if (!personalOffers(store,pool,actor,rules).contains(offer)) return null;
        return store.publishPersonal(pool,actor,offer.special(),offer.spec());
    }
}
