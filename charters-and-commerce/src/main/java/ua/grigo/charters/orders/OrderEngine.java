package ua.grigo.charters.orders;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The one place that decides what settlements ask for and what they use up. Each pass it observes a settlement
 * (stock, moods, who has been working, how its earlier requests ended), decides how many cards to show and how big
 * they are, and publishes them. Its decisions come from the database alone, so a restart changes nothing; it only
 * remembers when it last looked at each settlement. All calls run inside the caller's transaction on the database thread.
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
    /**
     * A settlement where nothing has moved for awakeSeconds rests: a pass looks at it once per checkSeconds, which is
     * enough for daily income, upkeep and moods. checkSeconds 0 looks at every settlement every time.
     */
    record Pace(long awakeSeconds, long checkSeconds) {
        static final Pace ALWAYS = new Pace(0,0);
    }
    record Offer(boolean special, Spec spec, OrderStore.Terms terms) {
        Offer(boolean special, Spec spec) { this(special,spec,OrderStore.Terms.NONE); }
    }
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
    private final Project project;
    private final OrderStore.StorageCap storage;
    private final Pace pace;
    private final RegionalEconomy economy;
    private final BiomeCatalog biomeCatalog;
    private final SurplusMarket surplus;
    private final MaterialGroups materialGroups;
    private final ItemValues values;
    private final EndgameConfig endgame;
    private final Map<String,Long> looked=new HashMap<>();
    /** Changed on the database thread only, but anyone may ask whether a settlement rests. */
    private final Set<String> resting=ConcurrentHashMap.newKeySet();

    Project project() { return project; }

    OrderEngine(OrderRotation plan) { this(plan,Tuning.NONE); }
    OrderEngine(OrderRotation plan,Tuning tuning) { this(plan,tuning,Project.NONE); }
    OrderEngine(OrderRotation plan,Tuning tuning,Project project) { this(plan,tuning,project,OrderStore.StorageCap.UNLIMITED); }
    OrderEngine(OrderRotation plan,Tuning tuning,Project project,OrderStore.StorageCap storage) { this(plan,tuning,project,storage,Pace.ALWAYS); }
    OrderEngine(OrderRotation plan,Tuning tuning,Project project,OrderStore.StorageCap storage,Pace pace) {
        this(plan,tuning,project,storage,pace,RegionalEconomy.NONE);
    }
    OrderEngine(OrderRotation plan,Tuning tuning,Project project,OrderStore.StorageCap storage,Pace pace,RegionalEconomy economy) {
        this(plan,tuning,project,storage,pace,economy,BiomeCatalog.DEFAULT,SurplusMarket.NONE,MaterialGroups.DEFAULT,null,EndgameConfig.NONE);
    }
    OrderEngine(OrderRotation plan,Tuning tuning,Project project,OrderStore.StorageCap storage,Pace pace,RegionalEconomy economy,
                BiomeCatalog biomeCatalog,SurplusMarket surplus,MaterialGroups materialGroups,ItemValues values,EndgameConfig endgame) {
        this.plan=plan;
        this.tuning=tuning;
        this.project=project;
        this.storage=storage==null?OrderStore.StorageCap.UNLIMITED:storage;
        this.pace=pace;
        this.economy=economy==null?RegionalEconomy.NONE:economy;
        this.biomeCatalog=biomeCatalog==null?BiomeCatalog.DEFAULT:biomeCatalog;
        this.surplus=surplus==null?SurplusMarket.NONE:surplus;
        this.materialGroups=materialGroups==null?MaterialGroups.DEFAULT:materialGroups;
        this.values=values;
        this.endgame=endgame==null?EndgameConfig.NONE:endgame;
    }

    static boolean isVillagePool(String pool) {
        return pool != null && pool.startsWith("v-");
    }

    /** The regular pass over every known settlement that is not resting. Returns how many it looked at. */
    int tick(OrderStore store) throws SQLException {
        // A finished batch wakes its village, so its payment is published in this very pass.
        store.finishBatches();
        if (!project.enabled()) store.pauseProjects();
        else if (project.bakery()==null) store.pauseProjectKind(Project.BAKERY);
        if (plan.candidates().isEmpty()) return 0;
        var pools = new LinkedHashSet<String>();
        pools.add(plan.pool());
        pools.addAll(store.settlements());
        int looks=0;
        for (String pool : pools) {
            if (due(store,pool)) {
                resting.remove(pool);
                look(store,pool);
                looks++;
            } else resting.add(pool);
        }
        return looks;
    }
    /** Somebody is about to read this board: a resting settlement first catches up with what time has changed. */
    void wake(OrderStore store,String pool) throws SQLException {
        if (!pool.equals(plan.pool()) && !store.isSettlement(pool)) return;
        store.stir(pool);
        catchUp(store,pool);
    }
    /** Somebody is about to read the orders of every settlement. Those that rest catch up and rest on. */
    void catchUp(OrderStore store) throws SQLException {
        for (String pool:resting()) catchUp(store,pool);
    }
    private void catchUp(OrderStore store,String pool) throws SQLException {
        if (!resting.remove(pool)) return;
        look(store,pool);
        // The second look asks for what the first may have used up.
        look(store,pool);
    }
    boolean rests(String pool) { return resting.contains(pool); }
    /** Those the latest pass left alone, for the administrator's overview. */
    Set<String> resting() { return Set.copyOf(resting); }
    private boolean due(OrderStore store,String pool) {
        if (pace.checkSeconds()<=0 || store.stirredWithin(pool,pace.awakeSeconds())) return true;
        Long last=looked.get(pool);
        // A clock set back would otherwise leave the settlement asleep until the old time returns.
        return last==null || store.time()-last>=pace.checkSeconds() || store.time()<last;
    }
    private void look(OrderStore store,String pool) throws SQLException {
        looked.put(pool,store.time());
        var profile=economy.profile(store,pool);
        var income=profile==null?plan.income():profile.income();
        if (!income.items().isEmpty()) store.income(pool,incomeUpToDemand(store,pool,income,profile==null));
        runRegionalEconomy(store,pool,profile);
        if (pool.equals(plan.pool()) || store.hasStock(pool)) rotateAndConsume(store,pool);
        // Everyday needs are paid for first; the building gets what the fund can still afford.
        if (project.enabled() && store.isSettlement(pool)) build(store,pool);
    }

    /** Announces the project, uses up every stage that is complete and keeps one card open for the current one. */
    private void build(OrderStore store,String pool) throws SQLException {
        if (pool.equals(plan.pool())) return;
        var site=store.project(pool,Project.STOREHOUSE);
        if (site==null) site=store.startProject(pool,Project.STOREHOUSE);
        if (project.bakery()==null) {
            buildSite(store,site,project,Project.STOREHOUSE,true);
            return;
        }
        var bakery=store.project(pool,Project.BAKERY);
        if (bakery==null) bakery=store.startProject(pool,Project.BAKERY);
        String priority=store.projectPriority(pool);
        if (priority==null) {
            long a=store.projectMaterials(site), b=store.projectMaterials(bakery);
            if (site.stage()>0 || bakery.stage()>0 || a+b>=project.voteAt()) {
                // A migrated village keeps the building already underway. Ties favour the granary.
                priority=site.stage()>0 || (bakery.stage()==0 && a>=b) ? Project.STOREHOUSE : Project.BAKERY;
                store.chooseProject(pool,priority);
            } else {
                buildSite(store,site,project,Project.STOREHOUSE,false);
                buildSite(store,bakery,project.bakery(),Project.BAKERY,false);
                return;
            }
        }
        if (priority.equals(Project.BAKERY) && !bakery.done()) {
            pauseSite(store,site);
            buildSite(store,bakery,project.bakery(),Project.BAKERY,true);
        } else if (!site.done()) {
            pauseSite(store,bakery);
            buildSite(store,site,project,Project.STOREHOUSE,true);
        } else {
            buildSite(store,bakery,project.bakery(),Project.BAKERY,true);
        }
        buildExtras(store,pool);
    }
    /** Starts and progresses unlocked civic & fortification buildings (townhall, walls, watchtower, gatehouse, etc.). */
    private void buildExtras(OrderStore store,String pool) throws SQLException {
        if (project.extras().isEmpty()) return;
        boolean dragonUnlocked=endgame.dragonUnlocked(store.hasMilestone(endgame.milestoneKey()));
        for (var entry:project.extras().entrySet()) {
            String kind=entry.getKey();
            Project extra=entry.getValue();
            if (extra==null || !extra.enabled()) continue;
            if (extra.requiresDragon() && !dragonUnlocked) continue;
            if (!extra.requiresProject().isEmpty() && !store.hasCompletedProject(pool,extra.requiresProject())) continue;
            var site=store.project(pool,kind);
            if (site==null) site=store.startProject(pool,kind);
            if (site.done()) {
                if (extra.repeatable()) {
                    store.resetRepeatableProject(site);
                    site=store.project(pool,kind);
                } else {
                    continue;
                }
            }
            buildSite(store,site,extra,kind,true);
        }
    }
    private static void pauseSite(OrderStore store,OrderStore.Site site) throws SQLException {
        for (var order:store.openProjectOrders(site.id())) store.dropProjectOrder(order);
    }
    private void buildSite(OrderStore store,OrderStore.Site site,Project plan,String kind,boolean canProgress) throws SQLException {
        while (!site.done()) {
            // An administrator may have shortened the list since the last stage.
            var needs=site.stage()<plan.stages().size() ? plan.stages().get(site.stage()).needs() : Map.<String,Integer>of();
            var missing=new HashMap<String,Integer>();
            for (var need:needs.entrySet()) {
                long lack=need.getValue()-store.quantity(OrderStore.reserve(site.id()),need.getKey());
                if (lack>0) missing.put(need.getKey(),(int)lack);
            }
            // A card from an earlier stage, a longer list or another bell would keep the next one off the board.
            var room=new HashMap<>(missing);
            for (var open:store.openProjectOrders(site.id())) {
                int left=open.spec().goal()-open.done();
                if (left>room.getOrDefault(open.spec().itemKey(),0)) store.dropProjectOrder(open);
                else room.merge(open.spec().itemKey(),-left,Integer::sum);
            }
            if (!missing.isEmpty()) {
                if (store.openProjectOrders(site.id()).isEmpty()) publishForProject(store,site,plan,needs,missing);
                return;
            }
            if (!canProgress) return;
            store.finishStage(site,needs,site.stage()>=plan.stages().size()-1);
            site=store.project(site.pool(),kind);
        }
    }
    private void publishForProject(OrderStore store,OrderStore.Site site,Project plan,Map<String,Integer> needs,Map<String,Integer> missing) throws SQLException {
        var items=new ArrayList<>(missing.keySet());
        items.sort(Comparator.<String>comparingDouble(item->-(double)missing.get(item)/needs.get(item)).thenComparing(Comparator.naturalOrder()));
        for (String item:items) {
            var card=projectCard(store,site.pool(),item,missing.get(item));
            if (card==null) continue;
            store.publishForProject(site,card.resized(plan.title()+" · "+plan.stages().get(site.stage()).title(),
                card.goal(),card.reward(),card.amount(),card.hours()).because("Матеріали підуть на будову, не на склад"));
            return;
        }
    }
    /** The village pays for building materials exactly as it does for its own stock. */
    private Spec rate(String item) {
        return plan.candidates().stream().map(OrderRotation.Candidate::spec).filter(spec->spec.itemKey().equals(item)).findFirst().orElse(null);
    }
    /** The next card for this material, or null while the fund cannot pay for one. */
    private Spec projectCard(OrderStore store,String pool,String item,int missing) throws SQLException {
        var rate=rate(item);
        if (rate!=null) return projectCard(rate,missing,store.quantity(OrderStore.fund(pool),rate.reward()));
        // Fallback: price any new material or #GROUP via ItemValues so Town Hall / fortifications work seamlessly.
        if (values==null) return null;
        String lookup=materialGroups.isGroup(item) ? materialGroups.canonical(item) : item;
        Integer unit=values.unit(lookup);
        if (unit==null || unit<=0) return null;
        int qty=Math.min(missing,64);
        long value=(long)unit*qty;
        int emeralds=(int)Math.max(1,values.emeraldEquivalent(value)/2);
        String reward="EMERALD";
        long fundEmeralds=store.quantity(OrderStore.fund(pool),reward);
        if (fundEmeralds<emeralds) {
            reward="COBBLESTONE";
            int cobbleUnit=Math.max(1,values.unit("COBBLESTONE")==null?1:values.unit("COBBLESTONE"));
            int cobble=(int)Math.max(1,Math.min(64,value/cobbleUnit));
            if (store.quantity(OrderStore.fund(pool),reward)<cobble) return null;
            return new Spec(item,Spec.Kind.SUPPLY,item,"","",qty,reward,cobble,48);
        }
        return new Spec(item,Spec.Kind.SUPPLY,item,"","",qty,reward,emeralds,48);
    }
    /** Whole lots of the rate; the last few pieces, fewer than a lot, make a card of their own. */
    private static Spec projectCard(Spec rate,int missing,long budget) {
        int lot=gcd(rate.goal(),rate.amount()), units=rate.goal()/lot, reward=rate.amount()/lot;
        if (missing<units) {
            int amount=Math.max(1,(int)((long)missing*rate.amount()/rate.goal()));
            return budget<amount ? null : rate.resized(rate.title(),missing,rate.reward(),amount,rate.hours());
        }
        int lots=(int)Math.min(Math.min(lot,missing/units),budget/reward);
        return lots==0 ? null : rate.resized(rate.title(),units*lots,rate.reward(),reward*lots,rate.hours());
    }
    /** order is the open card for this material, or 0; reward is what the village pays with; payable: the fund has enough of it for a card. */
    record Part(String item,int need,long have,long own,long order,String reward,boolean payable) {}
    /** own is everything this player has brought to the project so far. */
    record Building(OrderStore.Site site,List<Part> parts,long own,List<OrderStore.Contributor> contributors,
                    String priority,boolean queued,long votes) {}
    /** What the project screen shows, or null where there is nothing to build. */
    Building building(OrderStore store,String pool,String actor) throws SQLException {
        return building(store,pool,actor,Project.STOREHOUSE);
    }
    Building building(OrderStore store,String pool,String actor,String kind) throws SQLException {
        var plan=project.of(kind);
        var site=pool==null || plan==null || !plan.enabled() ? null : store.project(pool,kind);
        if (site==null) return null;
        String priority=project.bakery()==null?null:store.projectPriority(pool);
        String otherKind=kind.equals(Project.BAKERY)?Project.STOREHOUSE:Project.BAKERY;
        boolean coreVote=kind.equals(Project.STOREHOUSE) || kind.equals(Project.BAKERY);
        var other=coreVote && priority!=null && priority.equals(otherKind)?store.project(pool,otherKind):null;
        boolean queued=coreVote && !site.done() && other!=null && !other.done();
        var own=store.brought(site.id(),actor);
        var parts=new ArrayList<Part>();
        if (!site.done() && site.stage()<plan.stages().size()) {
            var open=store.openProjectOrders(site.id());
            for (var need:plan.stages().get(site.stage()).needs().entrySet()) {
                String item=need.getKey();
                long order=open.stream().filter(o->o.spec().itemKey().equals(item)).mapToLong(OrderStore.Order::id).findFirst().orElse(0);
                var rate=rate(item);
                long have=Math.min(need.getValue(),store.quantity(OrderStore.reserve(site.id()),item));
                parts.add(new Part(item,need.getValue(),have,own.getOrDefault(item,0L),order,rate==null?"":rate.reward(),
                    !queued && have<need.getValue() && projectCard(store,pool,item,(int)(need.getValue()-have))!=null));
            }
        }
        return new Building(site,parts,own.values().stream().mapToLong(Long::longValue).sum(),store.contributors(site.id()),
            priority,queued,store.projectMaterials(site));
    }
    /** A finished storehouse holds more, so the settlement aims for more. 100 is the usual size. */
    private int capacity(OrderStore store,String pool) throws SQLException {
        if (project.stockBonusPercent()<=0) return 100;
        var site=store.project(pool,Project.STOREHOUSE);
        return site!=null && site.done() ? 100+project.stockBonusPercent() : 100;
    }

    /** Hard stock capacity for one material in a settlement, expanded by a finished storehouse. 0 means unlimited. */
    int storageLimit(OrderStore store,String pool,String item) throws SQLException {
        return limit(item,capacity(store,pool));
    }
    /** The workshop's own materials always have room for two batches: one in use and one on the way. */
    private int limit(String item,int capacity) {
        int cap=storage.limit(item,capacity);
        if (cap<=0 || plan.carpentrySeconds()<=0) return cap;
        var recipe=plan.carpentry();
        int batch=item.equals(recipe.output()) ? recipe.produced() : item.equals(recipe.input()) ? recipe.consumed() : 0;
        return (int)Math.max(cap,Math.min(Integer.MAX_VALUE,2L*batch));
    }
    /** An administrator's order, unless filling it would lift the stock over the limit. */
    long publish(OrderStore store,String pool,Spec spec) throws SQLException {
        var before=room(store,pool,spec.itemKey());
        long id=store.publish(pool,spec);
        var after=room(store,pool,spec.itemKey());
        long full=after.stock()+after.taken();
        if (after.limit()>0 && full>after.limit() && full>before.stock()+before.taken())
            throw new IllegalArgumentException("Замовлення просить "+spec.goal()+". "+before.refusal());
        return id;
    }
    OrderStore.Room room(OrderStore store,String pool,String item) throws SQLException {
        return store.room(pool,item,storageLimit(store,pool,item));
    }
    boolean expanded(OrderStore store,String pool) throws SQLException { return project.enabled() && capacity(store,pool)>100; }
    /** A storehouse would raise the limits here: this settlement has one to build and has not finished it. */
    boolean canExpand(OrderStore store,String pool) throws SQLException {
        if (!project.enabled() || project.stockBonusPercent()<=0) return false;
        var site=store.project(pool,Project.STOREHOUSE);
        return site!=null && !site.done();
    }

    /** Income above the demand would put back everything the settlement uses up, and it would never ask again. */
    private OrderRotation.Income incomeUpToDemand(OrderStore store,String pool,OrderRotation.Income income,boolean useGenericGoals) throws SQLException {
        boolean living=useGenericGoals && plan.upkeep().periodSeconds()>0;
        if (!living && !storage.enabled()) return income;
        var moods=moods(store,pool);
        int capacity=capacity(store,pool);
        var items=new HashMap<String,OrderRotation.Stock>();
        for (var entry:income.items().entrySet()) {
            String item=entry.getKey();
            int cap=entry.getValue().cap();
            if (living) {
                int grown=(int)((long)cap*capacity/100);
                cap=Math.min(grown,plan.candidates().stream().filter(c->c.spec().itemKey().equals(item)).mapToInt(c->demand(moods,capacity,c)).max().orElse(grown));
            }
            var room=store.room(pool,item,limit(item,capacity));
            if (room.limit()>0) cap=(int)Math.min(cap,room.stock()+room.free());
            items.put(item,new OrderRotation.Stock(entry.getValue().amount(),cap));
        }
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

    /** Moods and a storehouse change the needs for ordinary stock. Regional cards follow a recipe or a fixed exchange. */
    private static int demand(List<VillageLife.Mood> moods,int capacity,OrderRotation.Candidate candidate) {
        return candidate.regional() ? candidate.desiredStock()
            : VillageLife.demand(moods,candidate.spec().itemKey(),(int)((long)candidate.desiredStock()*capacity/100));
    }

    /**
     * Stock goals by item, none above what the store holds: a share of an unreachable goal would never be used up, and
     * a full settlement would ask for nothing again. The logs of a working workshop are its input, so only its planks count.
     */
    Map<String,Integer> goals(OrderStore store,String pool) throws SQLException { return goals(store,pool,moods(store,pool)); }
    Map<String,Integer> goals(OrderStore store,String pool,List<VillageLife.Mood> moods) throws SQLException {
        var goals=new TreeMap<String,Integer>();
        int capacity=capacity(store,pool);
        for (var candidate:plan.candidates()) goals.merge(candidate.spec().itemKey(),demand(moods,capacity,candidate),Math::max);
        for (var need:regionalNeeds(economy.profile(store,pool),moods))
            goals.put(need.item(),VillageLife.demand(moods,need.item(),need.target()));
        var trade=economy.trade(store,pool);
        if (plan.hasCarpentry(trade)) goals.merge(plan.carpentry().output(),plan.carpentry().produced(),Math::max);
        else if (trade!=null) for (var candidate:biomeCatalog.forTrade(trade))
            goals.merge(candidate.spec().itemKey(),candidate.desiredStock(),Math::max);
        goals.replaceAll((item,goal)->{
            int limit=limit(item,capacity);
            return limit>0 ? Math.min(goal,limit) : goal;
        });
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
        if (pool==null || !plan.hasCarpentry(economy.trade(store,pool))) return null;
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
        if (!plan.candidates().isEmpty()) runRegionalEconomy(store,pool,economy.profile(store,pool));
        rotatePool(store,pool,false);
    }

    private List<RegionalEconomy.Need> regionalNeeds(RegionalEconomy.Profile profile,List<VillageLife.Mood> moods) {
        if (profile==null) return List.of();
        var needs=new LinkedHashMap<String,RegionalEconomy.Need>();
        for (var need:profile.imports()) needs.put(need.item(),need);
        for (var need:economy.events())
            if (VillageLife.demand(moods,need.item(),100)>100) needs.putIfAbsent(need.item(),need);
        return List.copyOf(needs.values());
    }

    private void runRegionalEconomy(OrderStore store,String pool,RegionalEconomy.Profile profile) throws SQLException {
        int capacity=capacity(store,pool);
        int extraSlots=store.extraRouteSlotsFor(pool,project);
        var moods=moods(store,pool);
        if (profile!=null) {
            economy.produce(store,pool,profile,item->limit(item,capacity));
            economy.dispatch(store,pool,regionalNeeds(profile,moods),moods,item->limit(item,capacity),extraSlots);
        }
        if (economy.haul().enabled() && store.isSettlement(pool)) {
            economy.dispatchInterVillageHauls(store,pool,goals(store,pool,moods),item->limit(item,capacity),values,extraSlots);
        }
    }
    void introduceVillageTrade(OrderStore store,String pool) throws SQLException {
        rotatePool(store,pool,true);
    }
    /** After a raid the untouched cards are withdrawn so the settlement can ask for what it needs now. */
    void afterRaid(OrderStore store,String pool) throws SQLException {
        var life=plan.life();
        if (!life.enabled() || life.raid()==null) return;
        int discount=store.villageRaidDiscount(pool,project);
        long raidDuration=discount<=0 ? life.raidSeconds() : Math.max(60L,life.raidSeconds()*(100-discount)/100L);
        store.raid(pool,raidDuration);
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
        var profile=economy.profile(store,pool);
        if (profile!=null) catalog.removeIf(candidate->profile.exports().containsKey(candidate.spec().itemKey()));
        var needs=regionalNeeds(profile,moods(store,pool));
        for (var need:needs) {
            catalog.removeIf(candidate->candidate.spec().itemKey().equals(need.item()));
            catalog.add(need.fallback());
        }
        var trade=economy.trade(store,pool);
        if (plan.hasCarpentry(trade)) {
            if (lacksPlanks(store,pool) && !hasLogs(store,pool)) catalog.add(trade.purchase(plan.carpentry().consumed()));
            catalog.add(plan.plankTrade());
        } else if (trade!=null) catalog.addAll(biomeCatalog.forTrade(trade));
        if (surplus.enabled() && store.isSettlement(pool)) {
            int capacity=capacity(store,pool);
            catalog.addAll(surplus.dailyCandidates(pool,store.time(),item->limit(item,capacity)));
        }
        if (store.isSettlement(pool) && !endgame.civicOrders().isEmpty()
                && store.hasCompletedProject(pool,Project.TOWNHALL)) {
            catalog.addAll(endgame.civicOrders());
        }
        if (store.isSettlement(pool) && !endgame.dragonOrders().isEmpty()
                && endgame.dragonUnlocked(store.hasMilestone(endgame.milestoneKey()))) {
            catalog.addAll(endgame.dragonOrders());
        }
        return catalog;
    }

    private void rotatePool(OrderStore store,String pool,boolean introduction) throws SQLException {
        if (plan.candidates().isEmpty()) return;
        boolean workshop=plan.hasCarpentry(economy.trade(store,pool));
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
        int capacity=capacity(store,pool);
        var seen=new ArrayList<Assessment>();
        for (var candidate:catalog) {
            var item=candidate.spec().itemKey();
            int demand=demand(moods,capacity,candidate);
            long missing=demand-store.projectedStock(pool,item,stale==null?0:stale.id());
            if (stale!=null && item.equals(stale.spec().reward())) missing-=stale.spec().amount();
            long last=store.lastRotationOrder(pool,candidate.id());
            var need=candidate.regional()?VillageLife.Need.USUAL:plan.life().need(moods,item,(double)missing/demand);
            int limit=limit(item,capacity);
            // A raid may want more than the storehouse holds. The need stays as pressing, only the card gets smaller.
            // The workshop's exchange goes on, or a full store would leave it without work.
            if (limit>0 && !candidate.id().equals(plan.plankTrade().id()))
                missing=Math.min(missing,limit-store.projectedStock(pool,item,stale==null?0:stale.id())-store.reservedRewards(pool,item,false));
            seen.add(new Assessment(candidate,demand,missing,candidate.regional()?100:tempo(store,pool,candidate.id()),need,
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
            if (candidate.id().startsWith("economy-") && store.hasActiveRoute(pool,spec.itemKey())) continue;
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

    private static int gcd(int a,int b) {
        while (b!=0) {
            int remainder=a%b;
            a=b;
            b=remainder;
        }
        return a;
    }

    /**
     * The batch follows urgency and tempo in whole lots of the configured rate, as far as the fund and the shortage
     * allow. The price is applied last and rounds down, so the configured rate is never exceeded.
     */
    private Spec shape(Spec spec,Assessment seen,long budget) {
        int whole=gcd(spec.goal(),spec.amount()), rewardPerLot=spec.amount()/whole, unitsPerLot=spec.goal()/whole;
        long wanted=Math.max(1,((long)whole*seen.batchPercent()+50)/100);
        int lots=(int)Math.min(wanted,Math.min(budget/rewardPerLot,seen.missing()/unitsPerLot));
        if (lots==0) return null;
        var need=seen.need();
        int hours=Math.max(1,spec.hours()*need.hoursPercent()/100);
        if (need.urgent() && plan.staleSeconds()>=24*3600L) hours=Math.max(hours,Math.min(spec.hours(),26));
        return spec.resized(spec.title(),unitsPerLot*lots,spec.reward(),
            (int)Math.max(1,(long)rewardPerLot*lots*need.pricePercent()/100),
            hours).because(need.line());
    }

    /** Whether the End is open, which some expeditions need. */
    boolean dragon(OrderStore store) throws SQLException {
        return endgame.dragonUnlocked(store.hasMilestone(endgame.milestoneKey()));
    }
    /** What the settlement makes or grows itself, so nobody would order it from afar. */
    Set<String> localGoods(OrderStore store,String pool) throws SQLException {
        var goods=new java.util.HashSet<String>();
        var trade=economy.trade(store,pool);
        if (trade!=null) for (var candidate:biomeCatalog.forTrade(trade))
            if (candidate.id().endsWith("-buy")) goods.add(candidate.spec().itemKey());
        var profile=economy.profile(store,pool);
        if (profile!=null) goods.addAll(profile.exports().keySet());
        return goods;
    }

    /** The next smaller size of a personal order: 128, 96, 64, 48, 32… */
    static int smaller(int goal) {
        int next=Integer.bitCount(goal)==1 ? goal*3/4 : goal*2/3;
        return next>=16 ? next/8*8 : next;
    }

    /**
     * A large order is rarely affordable in the one material its card pays with. The settlement then pays with whatever
     * it has most of, at the prices from orders.values; null if nothing in the fund is enough.
     */
    private Map.Entry<String,Integer> otherReward(OrderStore store,String pool,String item,int goal,int bonus,int reserve) throws SQLException {
        Integer unit = values==null ? null : values.unit(item);
        if (unit==null) return null;
        long worth = (long)unit*goal*(100+bonus)/100, most = 0;
        Map.Entry<String,Integer> best = null;
        for (var stock : store.wallet(OrderStore.fund(pool))) {
            Integer price = values.unit(stock.item());
            if (price==null || stock.item().equals(item) || worth<price) continue;
            long budget = store.personalBudget(pool,stock.item(),reserve), amount = worth/price;
            if (amount>budget || budget*price<=most) continue;
            most = budget*price;
            best = Map.entry(stock.item(),(int)amount);
        }
        return best;
    }

    /** Quotes only. Viewing a board leaves balances and cooldowns alone. */
    List<Offer> personalOffers(OrderStore store,String pool,String actor,OrderRotation.Personal rules) throws SQLException {
        if (!isVillagePool(pool)) return List.of();
        int rank = store.rankIndex(pool,actor);
        if (rank < 1 || rules.sizes().isEmpty() || plan.candidates().isEmpty()) return List.of();
        if (store.trustPause(pool,actor)>0) return List.of();
        var offers=new ArrayList<Offer>(2);
        int hours = (int)Math.max(1,rules.everySeconds()/3600);
        int size = OrderRotation.Personal.at(rules.sizes(),rank);
        var wanted = new ArrayList<>(plan.candidates());
        // The workshop buys exactly one shared batch. Rank multipliers must not enlarge it.
        var trade=economy.trade(store,pool);
        var workshop=trade!=null && plan.hasCarpentry(trade) ? Set.of(plan.carpentry().input(),plan.carpentry().output()) : Set.<String>of();
        if (trade!=null) for (var c:biomeCatalog.forTrade(trade))
            if (!workshop.contains(c.spec().itemKey()) && !workshop.contains(c.spec().reward())) wanted.add(c);
        var moods = moods(store,pool);
        int capacity = capacity(store,pool);
        var shortage = new HashMap<String,Double>();
        for (var c : wanted) shortage.put(c.id(), 1.0 - (double)store.quantity(OrderStore.fund(pool),c.spec().itemKey()) / demand(moods,capacity,c));
        wanted.sort(Comparator.<OrderRotation.Candidate>comparingDouble(c -> shortage.get(c.id())).reversed()
            .thenComparing(OrderRotation.Candidate::id));
        if (!store.askedRecently(pool,actor,false,rules.everySeconds())) {
            offer: for (int goal = size; goal >= 8; goal = smaller(goal)) for (var c : wanted) {
                var spec = c.spec();
                if (store.room(pool,spec.itemKey(),limit(spec.itemKey(),capacity)).free() < goal) continue;
                int bonus = shortage.get(c.id())>=0.75 ? OrderRotation.Personal.at(rules.bonusPercent(),rank) : 0;
                int amount = (int)((long)goal*spec.amount()*(100+bonus)/(spec.goal()*100L));
                String reward = spec.reward();
                if (amount < 1 || amount > store.personalBudget(pool,reward,rules.reserve(rank))) {
                    var other = otherReward(store,pool,spec.itemKey(),goal,bonus,rules.reserve(rank));
                    if (other == null) continue;
                    reward = other.getKey();
                    amount = other.getValue();
                }
                offers.add(new Offer(false,spec.resized("Особисте: "+spec.title(),goal,reward,amount,hours)));
                break offer;
            }
        }
        if (rank < rules.specialRank() || rules.specialAmounts().isEmpty()) return offers;
        int amount = OrderRotation.Personal.at(rules.specialAmounts(),rank);
        if (amount < 1 || store.askedRecently(pool,actor,true,rules.specialEverySeconds())) return offers;
        var trust = rules.trust();
        if (trust.perPlayer()>0 && store.askedSince(actor,RequestKind.ELDER,rules.specialEverySeconds())>=trust.perPlayer()) return offers;
        long count = store.specialCount(pool,actor);
        String book = trust.bookRank()>0 && rank>=trust.bookRank()
            ? trust.ventures().book(store.villageTrade(pool),pool.hashCode()*31L+actor.hashCode()+count) : "";
        var terms = book.isEmpty() ? OrderStore.Terms.NONE : new OrderStore.Terms("",0,book,"");
        if (!rules.specialItems().isEmpty()) {
            int kinds = rules.specialItems().size(), first = (int) Math.floorMod(count, (long) kinds);
            int scale = Math.clamp(rank - rules.specialRank() + 1, 1, OrderRotation.Personal.MOST_SCALE);
            var item = rules.specialItems().get(first);
            // The next thing on the list if there is no room for this one. With no room at all the request still stands:
            // other people's gifts must not take a player's weekly request away.
            for (int i=0;i<kinds;i++) {
                var other = rules.specialItems().get((first+i)%kinds);
                if (store.room(pool,other.target(),limit(other.target(),capacity)).free() < (long) other.goal()*scale) continue;
                item = other;
                break;
            }
            offers.add(new Offer(true, new Spec("Прохання старости: " + item.title(), Spec.Kind.SUPPLY,
                item.target(), "", "", item.goal() * scale, rules.specialReward(), amount, hours,false,item.reason()),terms));
        } else {
            var spec = wanted.getFirst().spec();
            offers.add(new Offer(true,spec.resized("Прохання старости: "+spec.title(),size,rules.specialReward(),amount,hours),terms));
        }
        return offers;
    }

    Long acceptPersonal(OrderStore store,String pool,String actor,OrderRotation.Personal rules,Offer offer) throws SQLException {
        if (!personalOffers(store,pool,actor,rules).contains(offer)) return null;
        return store.publishPersonal(pool,actor,offer.special()?RequestKind.ELDER:RequestKind.ORDINARY,offer.spec(),offer.terms());
    }
}
