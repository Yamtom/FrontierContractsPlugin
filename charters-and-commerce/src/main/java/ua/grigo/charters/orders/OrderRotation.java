package ua.grigo.charters.orders;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

record OrderRotation(String pool, int slots, List<Candidate> candidates, Income income, long staleSeconds,
                     long carpentrySeconds, Upkeep upkeep, Recipe carpentry, Candidate plankTrade) {
    record Recipe(String id,String input,int consumed,String output,int produced) {}
    static final Recipe CARPENTRY=new Recipe("spruce_planks","SPRUCE_LOG",4,"SPRUCE_PLANKS",16);
    static final int DEFAULT_PLANK_TRADE_STONE=16;
    static final long DEFAULT_CARPENTRY_SECONDS=300;
    static Candidate plankTradeFor(Recipe recipe, int stoneGoal) {
        return new Candidate("region-taiga-planks",
            new Spec("Бруківка за ялинові дошки",Spec.Kind.SUPPLY,"COBBLESTONE","","",stoneGoal,
                recipe.output(),recipe.produced(),48,false,"Муляр лагодить підмурок майстерні"),
            Math.max(stoneGoal * 3, 48));
    }
    private static final Candidate PLANK_TRADE=plankTradeFor(CARPENTRY, DEFAULT_PLANK_TRADE_STONE);
    record CarpentrySetup(int seconds, Recipe recipe, Candidate plankTrade) {}
    static CarpentrySetup configuredCarpentry(boolean enabled, int seconds, int inputLogs, int outputPlanks, int plankStone) {
        if (enabled && (seconds < 1 || inputLogs < 1 || outputPlanks < 1 || plankStone < 1)) {
            throw new IllegalArgumentException(
                "Перевірте orders.rotation.carpentry: batch-seconds, input-logs, output-planks і plank-trade-stone мають бути додатними.");
        }
        var recipe = new Recipe(CARPENTRY.id(), CARPENTRY.input(), Math.max(1, inputLogs),
            CARPENTRY.output(), Math.max(1, outputPlanks));
        return new CarpentrySetup(enabled ? seconds : 0, recipe, plankTradeFor(recipe, Math.max(1, plankStone)));
    }
    static String resolveReason(boolean explicitReason, String configuredReason, String defaultReason) {
        return explicitReason ? (configuredReason == null ? "" : configuredReason)
            : (defaultReason == null ? "" : defaultReason);
    }
    /** What a settlement produces on its own, once per period and only up to the cap. */
    record Income(long periodSeconds, Map<String,Stock> items) {}
    record Stock(int amount, int cap) {}
    /**
     * What a settlement uses up on its own, once per period: percent of each stock goal, and never below keepPercent
     * of it. Without it a settlement that has met every goal would never ask for anything again.
     */
    record Upkeep(long periodSeconds, int percent, int keepPercent) {
        static final Upkeep NONE = new Upkeep(0,0,0);
    }
    record SpecialItem(String title, String target, int goal, String reason) {
        SpecialItem(String title,String target,int goal) { this(title,target,goal,""); }
    }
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
        // The workshop buys exactly one shared batch. Rank multipliers must not enlarge it.
        var trade=store.villageTrade(pool);
        if (trade!=null && !hasCarpentry(trade)) wanted.addAll(trade.catalog());
        var shortage = new HashMap<String,Double>();
        for (var c : wanted) shortage.put(c.id(), 1.0 - (double)store.quantity(OrderStore.fund(pool),c.spec().itemKey()) / c.desiredStock());
        wanted.sort(Comparator.<Candidate>comparingDouble(c -> shortage.get(c.id())).reversed().thenComparing(Candidate::id));
        if (!store.askedRecently(pool,actor,false,rules.everySeconds())) {
            offer: for (int goal = size; goal >= 8; goal /= 2) for (var c : wanted) {
                var spec = c.spec();
                int bonus = shortage.get(c.id())>=0.75 ? Personal.at(rules.bonusPercent(),rank) : 0;
                int amount = (int)((long)goal*spec.amount()*(100+bonus)/(spec.goal()*100L));
                if (amount < 1 || amount > store.personalBudget(pool,spec.reward(),rules.reservePercent())) continue;
                offers.add(new Offer(false,spec.resized("Особисте: "+spec.title(),goal,spec.reward(),amount,hours)));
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
                item.target(), "", "", item.goal() * scale, rules.specialReward(), amount, hours,false,item.reason())));
        } else {
            var spec = wanted.getFirst().spec();
            offers.add(new Offer(true,spec.resized("Прохання старости: "+spec.title(),size,rules.specialReward(),amount,hours)));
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
    OrderRotation(String pool,int slots,List<Candidate> candidates,Income income,long staleSeconds) {
        this(pool,slots,candidates,income,staleSeconds,DEFAULT_CARPENTRY_SECONDS);
    }
    OrderRotation(String pool,int slots,List<Candidate> candidates,Income income,long staleSeconds,long carpentrySeconds) {
        this(pool,slots,candidates,income,staleSeconds,carpentrySeconds,Upkeep.NONE,CARPENTRY,PLANK_TRADE);
    }
    OrderRotation(String pool,int slots,List<Candidate> candidates,Income income,long staleSeconds,
                  long carpentrySeconds,Upkeep upkeep) {
        this(pool,slots,candidates,income,staleSeconds,carpentrySeconds,upkeep,CARPENTRY,PLANK_TRADE);
    }
    boolean hasCarpentry(VillageTrade trade) {
        return trade==VillageTrade.TAIGA && carpentrySeconds>0 && !candidates.isEmpty();
    }
    record Workshop(OrderStore.Batch batch,long logs,long planks,long reserved) {}
    enum WorkshopState { WAITING_LOGS, PREPARING, WORKING, READY }
    record WorkshopStatus(WorkshopState state, String headline, String detail, String actionBar) {}
    static String formatDuration(long seconds) {
        if (seconds<60) return "менше хвилини";
        long days=seconds/86400, hours=seconds%86400/3600, minutes=seconds%3600/60;
        if (days>0) return days+" д "+hours+" год";
        return hours>0 ? hours+" год "+minutes+" хв" : minutes+" хв";
    }
    static WorkshopStatus describeWorkshop(Workshop workshop,int needed,long nowEpochSeconds) {
        var batch=workshop.batch();
        if (batch!=null) {
            String left=formatDuration(Math.max(0,batch.readyAt()-nowEpochSeconds));
            return new WorkshopStatus(WorkshopState.WORKING,
                "У роботі · "+left,
                "Очікуємо дощок: "+batch.produced(),
                "Майстерня: "+left);
        }
        if (workshop.planks()+workshop.reserved()>0) {
            long total=workshop.planks()+workshop.reserved();
            return new WorkshopStatus(WorkshopState.READY,
                "Готово · ялинові дошки",
                "Вільно: "+workshop.planks()+" · На оплату: "+workshop.reserved(),
                "Майстерня: готово ("+total+" дощок)");
        }
        if (workshop.logs()>=needed) {
            return new WorkshopStatus(WorkshopState.PREPARING,
                "Готується до роботи",
                "Ялинові колоди: "+Math.min(needed,workshop.logs())+"/"+needed,
                "Майстерня: запуск партії");
        }
        return new WorkshopStatus(WorkshopState.WAITING_LOGS,
            "Очікує матеріалів",
            "Ялинові колоди: "+Math.min(needed,workshop.logs())+"/"+needed,
            "");
    }
    Workshop workshop(OrderStore store,String pool) throws SQLException {
        if (pool==null || !hasCarpentry(store.villageTrade(pool))) return null;
        return new Workshop(store.pendingBatch(pool),store.quantity(OrderStore.fund(pool),carpentry.input()),
            store.quantity(OrderStore.fund(pool),carpentry.output()),store.reservedRewards(pool,carpentry.output(),false));
    }
    record Candidate(String id, Spec spec, int desiredStock) {
        boolean regional() { return id.startsWith("region-"); }
    }
    private record Ranked(Candidate candidate,long missing,long lastOrder) {
        double shortage() { return (double)missing/candidate.desiredStock(); }
    }

    void refillSettlements(OrderStore store) throws SQLException {
        store.finishBatches();
        if (candidates.isEmpty()) return;
        if (!income.items().isEmpty()) {
            var pools = new LinkedHashSet<>(store.settlements());
            pools.add(pool);
            var arriving = incomeUpToGoals();
            for (String each : pools) store.income(each,arriving);
        }
        rotateAndConsume(store,pool);
        for (String settlement : store.fundedSettlements()) {
            if (!settlement.equals(pool)) rotateAndConsume(store,settlement);
        }
    }

    /** Income above a stock goal would put back everything the settlement uses up, and it would never ask again. */
    private Income incomeUpToGoals() {
        if (upkeep.periodSeconds()<=0) return income;
        var items=new HashMap<>(income.items());
        items.replaceAll((item,stock)->{
            int goal=candidates.stream().filter(c->c.spec().itemKey().equals(item)).mapToInt(Candidate::desiredStock).max().orElse(stock.cap());
            return new Stock(stock.amount(),Math.min(stock.cap(),goal));
        });
        return new Income(income.periodSeconds(),items);
    }

    /** Players' payments are reserved first; the settlement then lives on what is left. */
    private void rotateAndConsume(OrderStore store,String pool) throws SQLException {
        rotatePool(store,pool,false);
        if (upkeep.periodSeconds()>0 && store.upkeepDue(pool,upkeep.periodSeconds())) store.consume(pool,needs(store,pool));
    }

    /** Stock goals by item. The logs of a working workshop are its input, so only its planks count. */
    Map<String,Integer> goals(OrderStore store,String pool) throws SQLException {
        var goals=new TreeMap<String,Integer>();
        for (var candidate:candidates) goals.merge(candidate.spec().itemKey(),candidate.desiredStock(),Math::max);
        var trade=store.villageTrade(pool);
        if (hasCarpentry(trade)) goals.merge(carpentry.output(),carpentry.produced(),Math::max);
        else if (trade!=null) for (var candidate:trade.catalog())
            goals.merge(candidate.spec().itemKey(),candidate.desiredStock(),Math::max);
        return goals;
    }

    /** What the settlement would use up now. */
    Map<String,Integer> needs(OrderStore store,String pool) throws SQLException {
        if (upkeep.periodSeconds()<=0 || candidates.isEmpty()) return Map.of();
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
        return last==0 ? 0 : last+upkeep.periodSeconds();
    }

    void refill(OrderStore store) throws SQLException {
        refillPool(store,pool);
    }

    void refillPool(OrderStore store,String pool) throws SQLException {
        store.finishBatches();
        rotatePool(store,pool,false);
    }

    private void rotatePool(OrderStore store,String pool,boolean introduction) throws SQLException {
        if (candidates.isEmpty()) return;
        var catalog=new ArrayList<>(candidates);
        var trade=store.villageTrade(pool);
        boolean workshop=hasCarpentry(trade);
        if (workshop) {
            // A promised payment still belongs to the batch until the player earns it.
            long planks=store.projectedStock(pool,carpentry.output(),0)+store.reservedRewards(pool,carpentry.output(),false);
            if (planks<carpentry.produced()) {
                if (store.quantity(OrderStore.fund(pool),carpentry.input())>=carpentry.consumed()) {
                    store.startBatch(pool,carpentry,carpentrySeconds);
                } else {
                    catalog.add(trade.purchase(carpentry.consumed()));
                }
            }
            catalog.add(plankTrade);
        } else if (trade!=null) catalog.addAll(trade.catalog());
        if (introduction && store.activeRotationCount(pool)>=slots) replaceStale(store,pool,catalog,0,true);
        replaceStale(store,pool,catalog,staleSeconds,false);
        long free=slots-store.activeRotationCount(pool);
        // Keep one regional slot for the imminent payment, without cancelling any active order.
        if (workshop && free>0 && store.pendingBatch(pool)!=null
                && store.quantity(OrderStore.fund(pool),carpentry.output())==0
                && store.projectedStock(pool,plankTrade.spec().itemKey(),0)<plankTrade.desiredStock()
                && !store.regionalOrderOpen(pool,0)) free--;
        while (free-- > 0 && publishNext(store,pool,catalog,null,false)) {
            // Each publication changes the forecast and the remaining funds.
        }
    }

    void introduceVillageTrade(OrderStore store,String pool) throws SQLException {
        rotatePool(store,pool,true);
    }

    private static final Comparator<Ranked> ORDER = Comparator.<Ranked,Boolean>comparing(r->r.candidate().regional()).reversed()
        .thenComparing(Comparator.comparingDouble(Ranked::shortage).reversed())
        .thenComparingLong(Ranked::lastOrder).thenComparing(r->r.candidate().id());

    private void replaceStale(OrderStore store,String pool,List<Candidate> catalog,long age,boolean introduction) throws SQLException {
        if (!introduction && age<=0) return;
        for (var stale:store.untouchedRotation(pool,age)) {
            if (publishNext(store,pool,catalog,stale,introduction) && introduction) return;
        }
    }

    private boolean publishNext(OrderStore store,String pool,List<Candidate> catalog,OrderStore.Order stale,
                                boolean regionalOnly) throws SQLException {
        long replaced=stale==null?0:stale.id();
        boolean regionalOpen=store.regionalOrderOpen(pool,replaced);
        var ranked=new ArrayList<Ranked>();
        for (var candidate:catalog) {
            long last=store.lastRotationOrder(pool,candidate.id());
            if (last!=0 && store.order(last).state().equals("OPEN")) {
                continue;
            }
            if (regionalOnly && !candidate.regional()) continue;
            var item=candidate.spec().itemKey();
            long missing=candidate.desiredStock()-store.projectedStock(pool,item,replaced);
            if (stale!=null && item.equals(stale.spec().reward())) missing-=stale.spec().amount();
            if (missing>0) ranked.add(new Ranked(candidate,missing,last));
        }
        ranked.sort(ORDER);
        for (var entry:ranked) {
            var candidate=entry.candidate();
            if (candidate.regional() && regionalOpen) continue;
            var spec=candidate.spec();
            long budget=store.quantity(OrderStore.fund(pool),spec.reward());
            if (stale!=null && spec.reward().equals(stale.spec().reward())) budget+=stale.spec().amount();
            var affordable=affordableBatch(spec,budget,entry.missing());
            if (affordable==null) continue;
            if (stale!=null) store.cancel(stale.id());
            store.publishRotating(pool,candidate.id(),affordable);
            return true;
        }
        return false;
    }

    private static Spec affordableBatch(Spec spec,long budget,long missing) {
        if (budget>=spec.amount() && missing>=spec.goal()) return spec;
        int a=spec.goal(), b=spec.amount();
        while (b!=0) {
            int remainder=a%b;
            a=b;
            b=remainder;
        }
        int rewardPerLot=spec.amount()/a, unitsPerLot=spec.goal()/a;
        int lots=(int)Math.min(a,Math.min(budget/rewardPerLot,missing/unitsPerLot));
        if (lots==0) return null;
        return spec.resized(spec.title(),unitsPerLot*lots,spec.reward(),rewardPerLot*lots,spec.hours());
    }
}
