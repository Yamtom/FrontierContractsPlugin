package ua.grigo.charters.orders;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a settlement does for a player who pays in advance. The result waits on the account when the time is up,
 * the materials are used up, and the emeralds leave the game.
 */
record Services(int keepPercent,Scriptorium scriptorium,List<Good> goods,News news,Watch guard,Contract contract) {
    static final String EMERALD="EMERALD";
    Services(int keepPercent,Scriptorium scriptorium,List<Good> goods,News news,Watch guard) {
        this(keepPercent,scriptorium,goods,news,guard,null);
    }
    Services(int keepPercent,Scriptorium scriptorium,List<Good> goods,News news) {
        this(keepPercent,scriptorium,goods,news,null);
    }
    Services(int keepPercent,Scriptorium scriptorium,List<Good> goods) { this(keepPercent,scriptorium,goods,null); }
    static final Services NONE=new Services(0,null,List.of());

    enum ScriptoriumState { AVAILABLE, TRANSCRIBING, READY, NEEDS_SAMPLE }
    enum SpecialtyFit { SPECIALTY, NEUTRAL, OFF_SPECIALTY }
    record Specialty(String title,String summary,Set<String> enchantments) {}
    record Specialization(boolean strict,int specialtyEmeraldPercent,int specialtyCopiesPercent,
                          int specialtyTimePercent,int offSpecialtyEmeraldPercent,int offSpecialtyCopiesPercent,
                          Map<VillageTrade,Specialty> biomes) {
        static final Specialization NONE=new Specialization(false,100,100,100,100,100,Map.of());
        Specialization {
            var copy=new EnumMap<VillageTrade,Specialty>(VillageTrade.class);
            if (biomes!=null) copy.putAll(biomes);
            biomes=Map.copyOf(copy);
        }
        boolean active() { return !biomes.isEmpty(); }
        Specialty of(VillageTrade biome) { return biome==null ? null : biomes.get(biome); }
        SpecialtyFit fit(VillageTrade biome,Book book) {
            if (biome==null || biomes.isEmpty() || book==null) return SpecialtyFit.NEUTRAL;
            var mine=biomes.get(biome);
            if (mine!=null && mine.enchantments().contains(book.enchantment())) return SpecialtyFit.SPECIALTY;
            for (var entry:biomes.values()) {
                if (entry.enchantments().contains(book.enchantment())) return SpecialtyFit.OFF_SPECIALTY;
            }
            return SpecialtyFit.NEUTRAL;
        }
        List<VillageTrade> recommendedFor(Book book) {
            if (book==null || biomes.isEmpty()) return List.of();
            var list=new ArrayList<VillageTrade>();
            for (var trade:VillageTrade.values()) {
                var spec=biomes.get(trade);
                if (spec!=null && spec.enchantments().contains(book.enchantment())) list.add(trade);
            }
            return List.copyOf(list);
        }
    }
    record ScriptoriumCard(ScriptoriumState state,long copiesLeft,long remainingSeconds,Map<String,Integer> price,
                           long workSeconds,String discoverer,boolean quotaReached,SpecialtyFit fit) {}
    record ScriptoriumBadge(long usedSlots,int maxSlots,int activeForPlayer,int readyForPlayer,
                            long soonestRemainingSeconds,String specialtyTitle) {}

    /**
     * One sample allows a fixed number of copies. A book that has run out frees its slot and asks for a new sample.
     * reputation is per level and anvil cost, so a rare find counts for more than a common one.
     * onSite: samples and orders are taken only in the village itself, or the daily quota of every village could be
     * used up from one spot.
     */
    record Scriptorium(int slots,int copiesPerSample,int dailyCopies,long seconds,int emeralds,int emeraldsPerCost,
                       Map<String,Integer> materials,int reputation,long idleSeconds,Specialization specialization,boolean onSite) {
        Scriptorium(int slots,int copiesPerSample,int dailyCopies,long seconds,int emeralds,int emeraldsPerCost,
                    Map<String,Integer> materials,int reputation,long idleSeconds,Specialization specialization) {
            this(slots,copiesPerSample,dailyCopies,seconds,emeralds,emeraldsPerCost,materials,reputation,idleSeconds,
                specialization,true);
        }
        Scriptorium(int slots,int copiesPerSample,int dailyCopies,long seconds,int emeralds,int emeraldsPerCost,
                    Map<String,Integer> materials,int reputation,long idleSeconds) {
            this(slots,copiesPerSample,dailyCopies,seconds,emeralds,emeraldsPerCost,materials,reputation,idleSeconds,
                Specialization.NONE);
        }
        Scriptorium {
            if (specialization==null) specialization=Specialization.NONE;
        }
        Specialty specialty(VillageTrade biome) { return specialization.of(biome); }
        SpecialtyFit fit(VillageTrade biome,Book book) { return specialization.fit(biome,book); }
        int copiesFor(VillageTrade biome,Book book) {
            return switch (fit(biome,book)) {
                case SPECIALTY -> Math.max(1,(int)Math.round(copiesPerSample*specialization.specialtyCopiesPercent()/100.0));
                case OFF_SPECIALTY -> Math.max(1,(int)Math.round(copiesPerSample*specialization.offSpecialtyCopiesPercent()/100.0));
                case NEUTRAL -> copiesPerSample;
            };
        }
        long secondsFor(VillageTrade biome,Book book) {
            return fit(biome,book)==SpecialtyFit.SPECIALTY
                ? Math.max(1L,Math.round(seconds*specialization.specialtyTimePercent()/100.0))
                : seconds;
        }
        int reputation(Book book,int anvilCost) {
            return (int)Math.min(Integer.MAX_VALUE,(long)reputation*anvilCost*book.level());
        }
        int emeralds(Book book,int anvilCost) {
            return (int)Math.min(Integer.MAX_VALUE,emeralds+(long)emeraldsPerCost*anvilCost*book.level());
        }
        int emeralds(Book book,int anvilCost,VillageTrade biome) {
            int base=emeralds(book,anvilCost);
            if (base==0) return 0;
            return switch (fit(biome,book)) {
                case SPECIALTY -> Math.max(1,(int)Math.round(base*specialization.specialtyEmeraldPercent()/100.0));
                case OFF_SPECIALTY -> Math.max(1,(int)Math.round(base*specialization.offSpecialtyEmeraldPercent()/100.0));
                case NEUTRAL -> base;
            };
        }
        /** Emeralds first, then the materials. */
        Map<String,Integer> price(Book book,int anvilCost) {
            return price(book,anvilCost,null);
        }
        Map<String,Integer> price(Book book,int anvilCost,VillageTrade biome) {
            var price=new LinkedHashMap<String,Integer>();
            int fee=emeralds(book,anvilCost,biome);
            if (fee>0) price.put(EMERALD,fee);
            price.putAll(materials);
            return price;
        }
        ScriptoriumCard describeCard(OrderStore.CatalogEntry entry,Long pendingReadyAt,int anvilCost,
                                     int copiesToday,long now) {
            return describeCard(entry,pendingReadyAt,anvilCost,copiesToday,now,null);
        }
        ScriptoriumCard describeCard(OrderStore.CatalogEntry entry,Long pendingReadyAt,int anvilCost,
                                     int copiesToday,long now,VillageTrade biome) {
            var book=entry.book();
            var fit=fit(biome,book);
            long workSeconds=secondsFor(biome,book);
            if (pendingReadyAt!=null && pendingReadyAt<=now) {
                return new ScriptoriumCard(ScriptoriumState.READY,entry.copiesLeft(),0,Map.of(),workSeconds,
                    entry.discoverer(),copiesToday>=dailyCopies,fit);
            }
            if (pendingReadyAt!=null) {
                return new ScriptoriumCard(ScriptoriumState.TRANSCRIBING,entry.copiesLeft(),pendingReadyAt-now,
                    Map.of(),workSeconds,entry.discoverer(),copiesToday>=dailyCopies,fit);
            }
            if (entry.copiesLeft()>0) {
                return new ScriptoriumCard(ScriptoriumState.AVAILABLE,entry.copiesLeft(),0,
                    price(book,anvilCost,biome),workSeconds,entry.discoverer(),copiesToday>=dailyCopies,fit);
            }
            return new ScriptoriumCard(ScriptoriumState.NEEDS_SAMPLE,0,0,Map.of(),workSeconds,
                entry.discoverer(),copiesToday>=dailyCopies,fit);
        }
        ScriptoriumBadge describeBadge(long usedSlots,Map<String,Long> pendingWork,long now) {
            return describeBadge(usedSlots,pendingWork,now,null);
        }
        ScriptoriumBadge describeBadge(long usedSlots,Map<String,Long> pendingWork,long now,VillageTrade biome) {
            int active=0, ready=0;
            long soonest=Long.MAX_VALUE;
            if (pendingWork!=null) {
                for (var item:pendingWork.entrySet()) {
                    if (!Book.is(item.getKey())) continue;
                    long remaining=item.getValue()-now;
                    if (remaining<=0) {
                        ready++;
                    } else {
                        active++;
                        if (remaining<soonest) soonest=remaining;
                    }
                }
            }
            var spec=specialty(biome);
            return new ScriptoriumBadge(usedSlots,slots,active,ready,active>0?soonest:0,spec==null?null:spec.title());
        }
    }
    /** Goods made from the settlement's own stock. */
    record Good(String id,String title,Map<String,Integer> stock,int emeralds,String output,int amount,long seconds,Voice voice,
                String requiresProject) {
        Good(String id,String title,Map<String,Integer> stock,int emeralds,String output,int amount,long seconds,Voice voice) {
            this(id,title,stock,emeralds,output,amount,seconds,voice,"");
        }
        Good(String id,String title,Map<String,Integer> stock,int emeralds,String output,int amount,long seconds) {
            this(id,title,stock,emeralds,output,amount,seconds,Voice.NONE);
        }
        Good cheaper(int percent) {
            return new Good(id,title,stock,discounted(emeralds,percent),output,amount,seconds,voice,requiresProject);
        }
    }
    /** A price never drops to nothing, or the emeralds would stop leaving the game. */
    static int discounted(int emeralds,int percent) {
        return percent<=0 || emeralds<=1 ? emeralds : Math.max(1,(int)Math.round(emeralds*(100-percent)/100.0));
    }
    /** The same for a whole price; materials cost what they cost. */
    static Map<String,Integer> discounted(Map<String,Integer> price,int percent) {
        if (percent<=0 || !price.containsKey(EMERALD)) return price;
        var result=new LinkedHashMap<>(price);
        result.computeIfPresent(EMERALD,(item,n)->discounted(n,percent));
        return result;
    }
    /** Percent off for this player here: for the rank or for an established trade route, whichever is more. */
    static int off(OrderStore store,String pool,String actor,HaulConfig haul) throws SQLException {
        int route=haul!=null && haul.enabled() && store.hasAnyEstablishedRoute(pool,haul.establishedThreshold())
            ? haul.establishedServiceDiscountPercent() : 0;
        return Math.max(route,store.discount(pool,actor));
    }
    private static boolean unlocked(OrderStore store,String pool,Good good) throws SQLException {
        if (good.requiresProject().isEmpty()) return true;
        var site=store.project(pool,good.requiresProject());
        return site!=null && site.done();
    }
    /** What people say about a service, in words only: working when it goes on, lacking by the material that is short. */
    record Voice(String working,Map<String,String> lacking) {
        static final Voice NONE=new Voice("",Map.of());
    }
    /** A change that has lasted settleSeconds is told to those who dealt with the settlement during the last audienceSeconds. */
    record News(long settleSeconds,long audienceSeconds) {}
    /**
     * Gives a jobless villager a profession that stays without a workstation. New stock still needs the workstation,
     * and putting one down remains the free way to the same job.
     */
    record Contract(int emeralds,String requiresProject) {
        Contract(int emeralds) { this(emeralds,""); }
        Contract {
            requiresProject=requiresProject==null?"":requiresProject.trim().toLowerCase(java.util.Locale.ROOT);
        }
        record Job(String profession,String workstation) {}
        static final List<Job> JOBS=List.of(
            new Job("farmer","COMPOSTER"),new Job("fisherman","BARREL"),new Job("shepherd","LOOM"),
            new Job("fletcher","FLETCHING_TABLE"),new Job("librarian","LECTERN"),new Job("cartographer","CARTOGRAPHY_TABLE"),
            new Job("cleric","BREWING_STAND"),new Job("armorer","BLAST_FURNACE"),new Job("weaponsmith","GRINDSTONE"),
            new Job("toolsmith","SMITHING_TABLE"),new Job("butcher","SMOKER"),new Job("leatherworker","CAULDRON"),
            new Job("mason","STONECUTTER"));
        Contract cheaper(int percent) { return new Contract(discounted(emeralds,percent),requiresProject); }
        static boolean knows(String profession) { return JOBS.stream().anyMatch(job->job.profession().equals(profession)); }
    }
    record Watch(int emeralds,int bread,long seconds) {
        static final String FOOD="BREAD";
        Watch cheaper(int percent) { return new Watch(discounted(emeralds,percent),bread,seconds); }
        enum Event {
            STARTED("Вартовий голем заступив на службу. Громада видала хліб на зміну."),
            SUPPLIED("Громада видала хліб на наступну зміну. Вартовий голем лишається на посту."),
            PAUSED("Вартовий голем залишив пост. У коморі бракує вільного хліба."),
            RESUMED("Вартовий голем повернувся на пост. У коморі знову є хліб.");
            final String message;
            Event(String message) { this.message=message; }
        }
    }

    enum State { WORKING, LAST, PAUSED }
    /**
     * LAST: one more order would stop the service. item is what is short, why is the settlement's own explanation or "".
     * wanted: the board asks for this item, so an order helps too.
     */
    record Condition(State state,String item,String why,boolean wanted) {}
    static String advice(boolean wanted) {
        return wanted ? "Допоможе пожертва або замовлення на дошці." : "Допоможе пожертва.";
    }

    private static void require(boolean condition,String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
    private static void settlement(OrderStore store,String pool) throws SQLException {
        require(store.isSettlement(pool),"Послуги працюють лише в поселенні.");
    }

    /** first: this settlement has never seen the book. replaces: the neglected book that makes room for it, or null. */
    record Sample(boolean first,Book replaces) {}
    /** Refuses before anything is taken. */
    Sample checkSample(OrderStore store,String pool,Book book) throws SQLException {
        return checkSample(store,pool,book,Project.NONE);
    }
    Sample checkSample(OrderStore store,String pool,Book book,Project project) throws SQLException {
        settlement(store,pool);
        require(!book.copy(),"Копія зі Скрипторію не може бути зразком.");
        var biome=store.villageTrade(pool);
        if (scriptorium.specialization().strict() && scriptorium.fit(biome,book)==SpecialtyFit.OFF_SPECIALTY) {
            var mine=scriptorium.specialty(biome);
            var recommended=scriptorium.specialization().recommendedFor(book).stream()
                .map(VillageTrade::biomeLabel).toList();
            String here=mine!=null ? " («"+mine.title()+"»)" : "";
            String hint=recommended.isEmpty() ? "" : " Віднеси її в: "+String.join(", ",recommended)+".";
            throw new IllegalArgumentException("Цей Скрипторій"+here+" не переписує такий чар."+hint);
        }
        var entry=store.catalogEntry(pool,book);
        if (entry!=null && entry.copiesLeft()>0)
            throw new IllegalArgumentException("Ця книга вже є в каталозі. Залишилося копій: "+entry.copiesLeft()+".");
        Book replaces=null;
        int maxSlots=scriptorium.slots()+store.extraScriptoriumSlotsFor(pool,project);
        if (store.booksInUse(pool)>=maxSlots) {
            replaces=store.idleBook(pool,scriptorium.idleSeconds());
            require(replaces!=null,"У каталозі немає місця. Воно звільниться, коли в якоїсь книги закінчаться копії або її "
                +"довго ніхто не замовлятиме.");
        }
        return new Sample(entry==null,replaces);
    }
    /** The sample stays in the catalog. Its first discoverer gets a copy back and is remembered by the settlement. */
    boolean giveSample(OrderStore store,String pool,String actor,String name,Book book,int anvilCost) throws SQLException {
        return giveSample(store,pool,actor,name,book,anvilCost,Project.NONE);
    }
    boolean giveSample(OrderStore store,String pool,String actor,String name,Book book,int anvilCost,Project project) throws SQLException {
        var sample=checkSample(store,pool,book,project);
        boolean first=sample.first();
        var biome=store.villageTrade(pool);
        if (sample.replaces()!=null) store.withdraw(pool,sample.replaces());
        store.addSample(pool,actor,name,book,scriptorium.copiesFor(biome,book),
            first?scriptorium.reputation(book,anvilCost):0,scriptorium.materials(),
            first?scriptorium.secondsFor(biome,book):0);
        return first;
    }

    void checkCopy(OrderStore store,String pool,String actor,Book book) throws SQLException {
        settlement(store,pool);
        var entry=store.catalogEntry(pool,book);
        require(entry!=null && entry.copiesLeft()>0,"Потрібен новий зразок цієї книги.");
        require(!store.pendingWork(pool,actor).containsKey(book.key()),"Цю книгу для тебе вже переписують.");
        require(store.copiesToday(pool,actor)<scriptorium.dailyCopies(),
            "Сьогодні тут більше копій для тебе не зроблять. Повернися пізніше.");
    }
    long orderCopy(OrderStore store,String pool,String actor,Book book,int anvilCost) throws SQLException {
        return orderCopy(store,pool,actor,book,anvilCost,HaulConfig.NONE);
    }
    long orderCopy(OrderStore store,String pool,String actor,Book book,int anvilCost,HaulConfig haul) throws SQLException {
        checkCopy(store,pool,actor,book);
        var biome=store.villageTrade(pool);
        int fee=discounted(scriptorium.emeralds(book,anvilCost,biome),off(store,pool,actor,haul));
        return store.startTranscription(null,pool,actor,book.enchantment(),book.level(),scriptorium.materials(),
            EMERALD,fee,scriptorium.secondsFor(biome,book)).id();
    }

    /** What the services of a settlement are judged by. calm: the goals if nothing special were going on. */
    private record Storeroom(Map<String,Integer> goals,Map<String,Integer> calm,List<VillageLife.Mood> moods,
                             Map<String,Long> stock,Map<String,Long> used) {}
    private static Storeroom storeroom(OrderStore store,OrderEngine engine,String pool) throws SQLException {
        var moods=engine.moods(store,pool);
        var goals=engine.goals(store,pool,moods);
        return new Storeroom(goals,moods.isEmpty() ? goals : engine.goals(store,pool,List.of()),moods,
            amounts(store.wallet(OrderStore.fund(pool))),amounts(store.consumed(pool)));
    }
    private static Map<String,Long> amounts(List<OrderStore.Balance> rows) {
        var result=new HashMap<String,Long>();
        for (var row:rows) result.put(row.item(),row.quantity());
        return result;
    }
    /** The settlement never sells the last part of a stock goal: it pays for orders with it. */
    private long spare(Map<String,Integer> goals,Storeroom room,String item) {
        return room.stock().getOrDefault(item,0L)-((long)goals.getOrDefault(item,0)*keepPercent+99)/100;
    }
    /** The first material there is not enough of for this many orders, or "". */
    private String lacking(Storeroom room,Good good,int orders) {
        return good.stock().entrySet().stream().filter(part->spare(room.goals(),room,part.getKey())<(long)part.getValue()*orders)
            .map(Map.Entry::getKey).sorted().findFirst().orElse("");
    }
    private static final String DAILY="Громада витратила запас на щоденні потреби";
    /** Named only if it explains the shortage by itself: a mood that makes people save, or what they used up today. */
    private String why(Storeroom room,Good good,String item) {
        int need=good.stock().get(item);
        if (spare(room.calm(),room,item)>=need) {
            String line=VillageLife.reason(room.moods(),item);
            if (!line.isEmpty()) return line;
        }
        long used=room.used().getOrDefault(item,0L);
        return used>0 && spare(room.goals(),room,item)+used>=need ? DAILY : "";
    }
    /** How every service of the settlement is doing, for its screen. */
    Map<String,Condition> conditions(OrderStore store,OrderEngine engine,String pool) throws SQLException {
        var room=storeroom(store,engine,pool);
        var result=new HashMap<String,Condition>();
        for (var good:goods) {
            if (!unlocked(store,pool,good)) continue;
            String item=lacking(room,good,1);
            result.put(good.id(),!item.isEmpty() ? new Condition(State.PAUSED,item,why(room,good,item),store.wanted(pool,item))
                : new Condition(lacking(room,good,2).isEmpty() ? State.WORKING : State.LAST,"","",false));
        }
        return result;
    }

    /** The stock does not move where a settlement rests, so it is watched only while a change waits there to be told. */
    void watch(OrderStore store,OrderEngine engine,String shared) throws SQLException {
        if (guard!=null) store.upkeepWatch(guard,news==null?0:news.audienceSeconds(),engine==null?Project.NONE:engine.project());
        if (news==null) return;
        var unsettled=store.unsettledServices();
        for (String pool:store.settlements())
            if (!engine.rests(pool) || unsettled.contains(pool)) watchPool(store,engine,pool,shared);
    }
    /** Looking at every resting settlement puts off its next check, so its services are looked at here as well. */
    void catchUp(OrderStore store,OrderEngine engine,String shared) throws SQLException {
        var asleep=engine.resting();
        engine.catchUp(store);
        if (news!=null) for (String pool:asleep) if (store.isSettlement(pool)) watchPool(store,engine,pool,shared);
    }
    /** A mood may pass while the settlement rests, so the news is checked once more before it is told. */
    List<OrderStore.ServiceNews> takeNews(OrderStore store,OrderEngine engine,String actor) throws SQLException {
        if (news==null) return List.of();
        for (String pool:store.newsPools(actor)) watchPool(store,engine,pool,"");
        return store.takeServiceNews(actor);
    }
    /** The first look at a service only remembers how it is doing. The shared fund offers no services. */
    private void watchPool(OrderStore store,OrderEngine engine,String pool,String shared) throws SQLException {
        if (pool.equals(shared)) return;
        var known=store.serviceStates(pool);
        var offered=new HashSet<String>();
        if (!goods.isEmpty()) {
            var room=storeroom(store,engine,pool);
            for (var good:goods) {
                if (!unlocked(store,pool,good)) continue;
                offered.add(good.id());
                String item=lacking(room,good,1);
                String why=item.isEmpty() ? "" : why(room,good,item);
                var old=known.get(good.id());
                // What was used up stays the reason after its day has passed. A mood is one only while it lasts.
                if (why.isEmpty() && old!=null && old.lacking().equals(item) && old.why().equals(DAILY)) why=DAILY;
                follow(store,pool,good.id(),old,item,why);
            }
        }
        if (scriptorium!=null) for (var entry:store.catalog(pool)) {
            String key=entry.book().key();
            offered.add(key);
            follow(store,pool,key,known.get(key),entry.copiesLeft()>0 ? "" : key,"");
        }
        for (String service:known.keySet()) if (!offered.contains(service)) store.forgetService(pool,service);
    }
    private void follow(OrderStore store,String pool,String service,OrderStore.ServiceState old,String lacking,String why) throws SQLException {
        long now=store.time();
        boolean works=lacking.isEmpty();
        if (old==null) {
            store.saveService(pool,service,new OrderStore.ServiceState(lacking,why,now,works,
                works || store.serviceKnown(pool,service)));
            return;
        }
        // A start in the future was written by a wrong system clock.
        long since=works!=old.works() || old.since()>now ? now : old.since();
        boolean told=old.told(), launched=old.launched();
        if (works!=told && now-since>=news.settleSeconds()) {
            store.tellService(pool,service,works,!launched,news.audienceSeconds());
            told=works;
            launched|=works;
        }
        var state=new OrderStore.ServiceState(lacking,why,since,told,launched);
        if (!state.equals(old)) store.saveService(pool,service,state);
    }
    void checkGood(OrderStore store,OrderEngine engine,String pool,String actor,Good good) throws SQLException {
        settlement(store,pool);
        require(unlocked(store,pool,good),"Ця послуга відкриється після завершення будівництва.");
        require(!store.pendingWork(pool,actor).containsKey(good.id()),"Це замовлення для тебе вже виконують.");
        String item=lacking(storeroom(store,engine,pool),good,1);
        if (!item.isEmpty()) throw new IllegalArgumentException(
            good.voice().lacking().getOrDefault(item,"Громаді бракує запасів для цього")+". "+advice(store.wanted(pool,item)));
    }
    long orderGood(OrderStore store,OrderEngine engine,String pool,String actor,Good good) throws SQLException {
        return orderGood(store,engine,pool,actor,good,HaulConfig.NONE);
    }
    long orderGood(OrderStore store,OrderEngine engine,String pool,String actor,Good good,HaulConfig haul) throws SQLException {
        checkGood(store,engine,pool,actor,good);
        return store.startService(pool,actor,good.cheaper(off(store,pool,actor,haul)));
    }
}
