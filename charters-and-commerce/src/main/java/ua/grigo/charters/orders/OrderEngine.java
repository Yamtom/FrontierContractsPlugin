package ua.grigo.charters.orders;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The one place that decides what settlements ask for and what they use up. Each pass it observes a settlement
 * (stock, moods, who has been working, how its earlier requests ended), decides how many cards to show and how big
 * they are, and publishes them. It keeps no memory of its own: everything is read from the database, so a restart
 * changes nothing. All calls run inside the caller's transaction on the database thread.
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
    /** One candidate as the engine sees it right now. missing leaves out what open orders and a running batch will bring. */
    record Assessment(OrderRotation.Candidate candidate, int demand, long missing, int tempoPercent,
                      VillageLife.Need need, long lastOrder, boolean open) {
        double shortage() { return (double)missing/demand; }
        int batchPercent() { return need.goalPercent()*tempoPercent/100; }
    }
    /** Candidates come most pressing first. */
    record Reading(List<VillageLife.Mood> moods, long workers, int slots, List<Assessment> candidates) {}

    private static final Comparator<Assessment> ORDER = Comparator.<Assessment,Boolean>comparing(a->a.candidate().regional()).reversed()
        .thenComparing(Comparator.comparingDouble(Assessment::shortage).reversed())
        .thenComparingLong(Assessment::lastOrder).thenComparing(a->a.candidate().id());

    private final OrderRotation plan;
    private final Tuning tuning;

    OrderEngine(OrderRotation plan) { this(plan,Tuning.NONE); }
    OrderEngine(OrderRotation plan,Tuning tuning) { this.plan=plan; this.tuning=tuning; }

    static boolean isVillagePool(String pool) {
        return pool != null && pool.startsWith("v-");
    }

    /** The regular pass over every known settlement. */
    void tick(OrderStore store) throws SQLException {
        store.finishBatches();
        if (plan.candidates().isEmpty()) return;
        if (!plan.income().items().isEmpty()) {
            var pools = new LinkedHashSet<>(store.settlements());
            pools.add(plan.pool());
            for (String each : pools) store.income(each,incomeUpToDemand(store,each));
        }
        rotateAndConsume(store,plan.pool());
        for (String settlement : store.fundedSettlements()) {
            if (!settlement.equals(plan.pool())) rotateAndConsume(store,settlement);
        }
    }

    /** Income above the demand would put back everything the settlement uses up, and it would never ask again. */
    private OrderRotation.Income incomeUpToDemand(OrderStore store,String pool) throws SQLException {
        var income=plan.income();
        if (plan.upkeep().periodSeconds()<=0) return income;
        var moods=moods(store,pool);
        var items=new HashMap<>(income.items());
        items.replaceAll((item,stock)->{
            int goal=plan.candidates().stream().filter(c->c.spec().itemKey().equals(item)).mapToInt(c->demand(moods,c)).max().orElse(stock.cap());
            return new OrderRotation.Stock(stock.amount(),Math.min(stock.cap(),goal));
        });
        return new OrderRotation.Income(income.periodSeconds(),items);
    }

    /** Players' payments are reserved first; the settlement then lives on what is left. */
    private void rotateAndConsume(OrderStore store,String pool) throws SQLException {
        rotatePool(store,pool,false);
        if (plan.upkeep().periodSeconds()>0 && store.upkeepDue(pool,plan.upkeep().periodSeconds())) store.consume(pool,needs(store,pool));
    }

    /** What this settlement is living through right now. */
    List<VillageLife.Mood> moods(OrderStore store,String pool) throws SQLException {
        var life=plan.life();
        return life.enabled() ? life.moods(pool,store.time(),store.raided(pool,life.raidSeconds())) : List.of();
    }

    /** Moods change the needs for ordinary stock. Regional cards follow a recipe or a fixed exchange. */
    private static int demand(List<VillageLife.Mood> moods,OrderRotation.Candidate candidate) {
        return candidate.regional() ? candidate.desiredStock()
            : VillageLife.demand(moods,candidate.spec().itemKey(),candidate.desiredStock());
    }

    /** Stock goals by item. The logs of a working workshop are its input, so only its planks count. */
    Map<String,Integer> goals(OrderStore store,String pool) throws SQLException {
        var goals=new TreeMap<String,Integer>();
        var moods=moods(store,pool);
        for (var candidate:plan.candidates()) goals.merge(candidate.spec().itemKey(),demand(moods,candidate),Math::max);
        var trade=store.villageTrade(pool);
        if (plan.hasCarpentry(trade)) goals.merge(plan.carpentry().output(),plan.carpentry().produced(),Math::max);
        else if (trade!=null) for (var candidate:trade.catalog())
            goals.merge(candidate.spec().itemKey(),candidate.desiredStock(),Math::max);
        return goals;
    }

    /** What the settlement would use up now. */
    Map<String,Integer> needs(OrderStore store,String pool) throws SQLException {
        var upkeep=plan.upkeep();
        if (upkeep.periodSeconds()<=0 || plan.candidates().isEmpty()) return Map.of();
        var needs=new TreeMap<String,Integer>();
        for (var goal:goals(store,pool).entrySet()) {
            long keep=((long)goal.getValue()*upkeep.keepPercent()+99)/100;
            long spare=store.quantity(OrderStore.fund(pool),goal.getKey())-keep;
            long use=Math.min(spare,Math.max(1,(long)goal.getValue()*upkeep.percent()/100));
            if (use>0) needs.put(goal.getKey(),(int)use);
        }
        return needs;
    }

    /** When the settlement will next use up something, in epoch seconds; 0 if it has nothing to spare. */
    long nextUse(OrderStore store,String pool) throws SQLException {
        if (pool==null || needs(store,pool).isEmpty()) return 0;
        long last=store.lastUpkeep(pool);
        return last==0 ? 0 : last+plan.upkeep().periodSeconds();
    }

    OrderRotation.Workshop workshop(OrderStore store,String pool) throws SQLException {
        if (pool==null || !plan.hasCarpentry(store.villageTrade(pool))) return null;
        var recipe=plan.carpentry();
        return new OrderRotation.Workshop(store.pendingBatch(pool),store.quantity(OrderStore.fund(pool),recipe.input()),
            store.quantity(OrderStore.fund(pool),recipe.output()),store.reservedRewards(pool,recipe.output(),false));
    }

    /** Everything the engine takes into account, without changing anything. */
    Reading observe(OrderStore store,String pool) throws SQLException {
        long workers=workers(store,pool);
        return new Reading(moods(store,pool),workers,slots(workers),assess(store,pool,catalog(store,pool),null));
    }
    private long workers(OrderStore store,String pool) throws SQLException {
        return tuning.playersPerSlot()>0 ? store.workers(pool,tuning.crewSeconds()) : 0;
    }
    /** More people at work get more cards to choose from. */
    private int slots(long workers) {
        if (tuning.playersPerSlot()<=0 || workers<2) return plan.slots();
        return (int)Math.min(Math.max(plan.slots(),tuning.maxSlots()),plan.slots()+(workers-1)/tuning.playersPerSlot());
    }

    /** Finished cards teach the size of the next one: filled ones grow it, ignored ones shrink it. */
    private int tempo(OrderStore store,String pool,String template) throws SQLException {
        if (tuning.memory()<=0) return 100;
        int score=0;
        for (var past:store.outcomes(pool,template,tuning.memory())) {
            if (past.completed()) score++;
            else if (past.done()==0) score--;
        }
        return Math.clamp(100+score*tuning.tempoStep(),tuning.tempoMin(),tuning.tempoMax());
    }

    void refill(OrderStore store,String pool) throws SQLException {
        store.finishBatches();
        rotatePool(store,pool,false);
    }
    void introduceVillageTrade(OrderStore store,String pool) throws SQLException {
        rotatePool(store,pool,true);
    }
    /** After a raid the untouched cards are withdrawn so the settlement can ask for what it needs now. */
    void afterRaid(OrderStore store,String pool) throws SQLException {
        var life=plan.life();
        if (!life.enabled() || life.raid()==null) return;
        store.raid(pool,life.raidSeconds());
        for (var card:store.untouchedRotation(pool,0)) if (!store.regionalOrder(card.id())) store.withdrawRotation(card.id());
        refill(store,pool);
    }

    /** A promised payment still belongs to the batch until the player earns it. */
    private boolean lacksPlanks(OrderStore store,String pool) throws SQLException {
        String planks=plan.carpentry().output();
        return store.projectedStock(pool,planks,0)+store.reservedRewards(pool,planks,false)<plan.carpentry().produced();
    }
    private boolean hasLogs(OrderStore store,String pool) throws SQLException {
        return store.quantity(OrderStore.fund(pool),plan.carpentry().input())>=plan.carpentry().consumed();
    }
    private List<OrderRotation.Candidate> catalog(OrderStore store,String pool) throws SQLException {
        var catalog=new ArrayList<>(plan.candidates());
        var trade=store.villageTrade(pool);
        if (plan.hasCarpentry(trade)) {
            if (lacksPlanks(store,pool) && !hasLogs(store,pool)) catalog.add(trade.purchase(plan.carpentry().consumed()));
            catalog.add(plan.plankTrade());
        } else if (trade!=null) catalog.addAll(trade.catalog());
        return catalog;
    }

    private void rotatePool(OrderStore store,String pool,boolean introduction) throws SQLException {
        if (plan.candidates().isEmpty()) return;
        boolean workshop=plan.hasCarpentry(store.villageTrade(pool));
        if (workshop && lacksPlanks(store,pool) && hasLogs(store,pool)) store.startBatch(pool,plan.carpentry(),plan.carpentrySeconds());
        var catalog=catalog(store,pool);
        int slots=slots(workers(store,pool));
        if (introduction && store.activeRotationCount(pool)>=slots) replaceStale(store,pool,catalog,0,true);
        replaceStale(store,pool,catalog,plan.staleSeconds(),false);
        long free=slots-store.activeRotationCount(pool);
        // Keep one regional slot for the imminent payment, without cancelling any active order.
        var trade=plan.plankTrade();
        if (workshop && free>0 && store.pendingBatch(pool)!=null
                && store.quantity(OrderStore.fund(pool),plan.carpentry().output())==0
                && store.projectedStock(pool,trade.spec().itemKey(),0)<trade.desiredStock()
                && !store.regionalOrderOpen(pool,0)) free--;
        while (free-- > 0 && publishNext(store,pool,catalog,null,false)) {
            // Each publication changes the forecast and the remaining funds.
        }
    }

    private void replaceStale(OrderStore store,String pool,List<OrderRotation.Candidate> catalog,long age,boolean introduction) throws SQLException {
        if (!introduction && age<=0) return;
        for (var stale:store.untouchedRotation(pool,age)) {
            if (publishNext(store,pool,catalog,stale,introduction) && introduction) return;
        }
    }

    /** stale is an untouched card that would make way, so its reward and its delivery no longer count. */
    private List<Assessment> assess(OrderStore store,String pool,List<OrderRotation.Candidate> catalog,OrderStore.Order stale) throws SQLException {
        var moods=moods(store,pool);
        var seen=new ArrayList<Assessment>();
        for (var candidate:catalog) {
            var item=candidate.spec().itemKey();
            int demand=demand(moods,candidate);
            long missing=demand-store.projectedStock(pool,item,stale==null?0:stale.id());
            if (stale!=null && item.equals(stale.spec().reward())) missing-=stale.spec().amount();
            long last=store.lastRotationOrder(pool,candidate.id());
            seen.add(new Assessment(candidate,demand,missing,candidate.regional()?100:tempo(store,pool,candidate.id()),
                candidate.regional()?VillageLife.Need.USUAL:plan.life().need(moods,item,(double)missing/demand),
                last,last!=0 && store.order(last).state().equals("OPEN")));
        }
        seen.sort(ORDER);
        return seen;
    }

    private boolean publishNext(OrderStore store,String pool,List<OrderRotation.Candidate> catalog,OrderStore.Order stale,
                                boolean introduction) throws SQLException {
        boolean regionalOpen=store.regionalOrderOpen(pool,stale==null?0:stale.id());
        for (var seen:assess(store,pool,catalog,stale)) {
            if (seen.open() || seen.missing()<=0) continue;
            var candidate=seen.candidate();
            if (candidate.regional() ? regionalOpen : introduction) continue;
            var spec=candidate.spec();
            long budget=store.quantity(OrderStore.fund(pool),spec.reward());
            if (stale!=null && spec.reward().equals(stale.spec().reward())) budget+=stale.spec().amount();
            var card=shape(spec,seen,budget);
            if (card==null) continue;
            if (introduction) store.withdrawRotation(stale.id());
            else if (stale!=null) store.cancel(stale.id());
            store.publishRotating(pool,candidate.id(),card,seen.need().urgent());
            return true;
        }
        return false;
    }

    /**
     * The batch follows urgency and tempo in whole lots of the configured rate, as far as the fund and the shortage
     * allow. The price is applied last and rounds down, so the configured rate is never exceeded.
     */
    private static Spec shape(Spec spec,Assessment seen,long budget) {
        int a=spec.goal(), b=spec.amount();
        while (b!=0) {
            int remainder=a%b;
            a=b;
            b=remainder;
        }
        int rewardPerLot=spec.amount()/a, unitsPerLot=spec.goal()/a;
        long wanted=Math.max(1,((long)a*seen.batchPercent()+50)/100);
        int lots=(int)Math.min(wanted,Math.min(budget/rewardPerLot,seen.missing()/unitsPerLot));
        if (lots==0) return null;
        var need=seen.need();
        return spec.resized(spec.title(),unitsPerLot*lots,spec.reward(),
            (int)Math.max(1,(long)rewardPerLot*lots*need.pricePercent()/100),
            Math.max(1,spec.hours()*need.hoursPercent()/100)).because(need.line());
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
        // The workshop buys exactly one shared batch. Rank multipliers must not enlarge it.
        var trade=store.villageTrade(pool);
        if (trade!=null && !plan.hasCarpentry(trade)) wanted.addAll(trade.catalog());
        var moods = moods(store,pool);
        var shortage = new HashMap<String,Double>();
        for (var c : wanted) shortage.put(c.id(), 1.0 - (double)store.quantity(OrderStore.fund(pool),c.spec().itemKey()) / demand(moods,c));
        wanted.sort(Comparator.<OrderRotation.Candidate>comparingDouble(c -> shortage.get(c.id())).reversed()
            .thenComparing(OrderRotation.Candidate::id));
        if (!store.askedRecently(pool,actor,false,rules.everySeconds())) {
            offer: for (int goal = size; goal >= 8; goal /= 2) for (var c : wanted) {
                var spec = c.spec();
                int bonus = shortage.get(c.id())>=0.75 ? OrderRotation.Personal.at(rules.bonusPercent(),rank) : 0;
                int amount = (int)((long)goal*spec.amount()*(100+bonus)/(spec.goal()*100L));
                if (amount < 1 || amount > store.personalBudget(pool,spec.reward(),rules.reservePercent())) continue;
                offers.add(new Offer(false,spec.resized("Особисте: "+spec.title(),goal,spec.reward(),amount,hours)));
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
                item.target(), "", "", item.goal() * scale, rules.specialReward(), amount, hours,false,item.reason())));
        } else {
            var spec = wanted.getFirst().spec();
            offers.add(new Offer(true,spec.resized("Прохання старости: "+spec.title(),size,rules.specialReward(),amount,hours)));
        }
        return offers;
    }

    Long acceptPersonal(OrderStore store,String pool,String actor,OrderRotation.Personal rules,Offer offer) throws SQLException {
        if (!personalOffers(store,pool,actor,rules).contains(offer)) return null;
        return store.publishPersonal(pool,actor,offer.special(),offer.spec());
    }
}
