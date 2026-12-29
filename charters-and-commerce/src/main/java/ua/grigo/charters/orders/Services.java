package ua.grigo.charters.orders;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a settlement does for a player who pays in advance. The result waits on the account when the time is up,
 * the materials are used up, and the emeralds leave the game.
 */
record Services(int keepPercent,Scriptorium scriptorium,List<Good> goods) {
    static final String EMERALD="EMERALD";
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
     */
    record Scriptorium(int slots,int copiesPerSample,int dailyCopies,long seconds,int emeralds,int emeraldsPerCost,
                       Map<String,Integer> materials,int reputation,long idleSeconds,Specialization specialization) {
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
    record Good(String id,String title,Map<String,Integer> stock,int emeralds,String output,int amount,long seconds) {}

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
        if (store.booksInUse(pool)>=scriptorium.slots()) {
            replaces=store.idleBook(pool,scriptorium.idleSeconds());
            require(replaces!=null,"У каталозі немає місця. Воно звільниться, коли в якоїсь книги закінчаться копії або її "
                +"довго ніхто не замовлятиме.");
        }
        return new Sample(entry==null,replaces);
    }
    /** The sample stays in the catalog. Its first discoverer gets a copy back and is remembered by the settlement. */
    boolean giveSample(OrderStore store,String pool,String actor,String name,Book book,int anvilCost) throws SQLException {
        var sample=checkSample(store,pool,book);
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
        checkCopy(store,pool,actor,book);
        var biome=store.villageTrade(pool);
        return store.startTranscription(null,pool,actor,book.enchantment(),book.level(),scriptorium.materials(),
            EMERALD,scriptorium.emeralds(book,anvilCost,biome),scriptorium.secondsFor(biome,book)).id();
    }

    /** The settlement never sells the last part of a stock goal: it pays for orders with it. */
    boolean inStock(OrderStore store,OrderEngine engine,String pool,Good good) throws SQLException {
        var goals=engine.goals(store,pool);
        for (var part:good.stock().entrySet()) {
            long keep=((long)goals.getOrDefault(part.getKey(),0)*keepPercent+99)/100;
            if (store.quantity(OrderStore.fund(pool),part.getKey())-keep<part.getValue()) return false;
        }
        return true;
    }
    void checkGood(OrderStore store,OrderEngine engine,String pool,String actor,Good good) throws SQLException {
        settlement(store,pool);
        require(!store.pendingWork(pool,actor).containsKey(good.id()),"Це замовлення для тебе вже виконують.");
        require(inStock(store,engine,pool,good),"Громаді бракує запасів для цього. Спробуй пізніше.");
    }
    long orderGood(OrderStore store,OrderEngine engine,String pool,String actor,Good good) throws SQLException {
        checkGood(store,engine,pool,actor,good);
        return store.startService(pool,actor,good);
    }
}
