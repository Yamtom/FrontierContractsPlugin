package ua.grigo.charters.orders;

import java.sql.SQLException;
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
    record ScriptoriumCard(ScriptoriumState state,long copiesLeft,long remainingSeconds,Map<String,Integer> price,
                           long workSeconds,String discoverer,boolean quotaReached) {}
    record ScriptoriumBadge(long usedSlots,int maxSlots,int activeForPlayer,int readyForPlayer,
                            long soonestRemainingSeconds) {}

    /**
     * One sample allows a fixed number of copies. A book that has run out frees its slot and asks for a new sample.
     * reputation is per level and anvil cost, so a rare find counts for more than a common one.
     * specialization: enchantments that only villages of the listing biomes take samples of; the rest are taken everywhere.
     */
    record Scriptorium(int slots,int copiesPerSample,int dailyCopies,long seconds,int emeralds,int emeraldsPerCost,
                       Map<String,Integer> materials,int reputation,long idleSeconds,
                       Map<VillageTrade,Set<String>> specialization) {
        Scriptorium(int slots,int copiesPerSample,int dailyCopies,long seconds,int emeralds,int emeraldsPerCost,
                    Map<String,Integer> materials,int reputation,long idleSeconds) {
            this(slots,copiesPerSample,dailyCopies,seconds,emeralds,emeraldsPerCost,materials,reputation,idleSeconds,Map.of());
        }
        /** A settlement of an unknown biome takes everything. */
        boolean accepts(VillageTrade biome,String enchantment) {
            return biome==null || specialization.getOrDefault(biome,Set.of()).contains(enchantment)
                || takenBy(enchantment).isEmpty();
        }
        /** The biomes that claim this enchantment; none means that every village takes it. */
        List<VillageTrade> takenBy(String enchantment) {
            return java.util.Arrays.stream(VillageTrade.values())
                .filter(biome->specialization.getOrDefault(biome,Set.of()).contains(enchantment)).toList();
        }
        int reputation(Book book,int anvilCost) {
            return (int)Math.min(Integer.MAX_VALUE,(long)reputation*anvilCost*book.level());
        }
        int emeralds(Book book,int anvilCost) {
            return (int)Math.min(Integer.MAX_VALUE,emeralds+(long)emeraldsPerCost*anvilCost*book.level());
        }
        /** Emeralds first, then the materials. */
        Map<String,Integer> price(Book book,int anvilCost) {
            var price=new LinkedHashMap<String,Integer>();
            int fee=emeralds(book,anvilCost);
            if (fee>0) price.put(EMERALD,fee);
            price.putAll(materials);
            return price;
        }
        ScriptoriumCard describeCard(OrderStore.CatalogEntry entry,Long pendingReadyAt,int anvilCost,
                                     int copiesToday,long now) {
            if (pendingReadyAt!=null && pendingReadyAt<=now) {
                return new ScriptoriumCard(ScriptoriumState.READY,entry.copiesLeft(),0,Map.of(),seconds,
                    entry.discoverer(),copiesToday>=dailyCopies);
            }
            if (pendingReadyAt!=null) {
                return new ScriptoriumCard(ScriptoriumState.TRANSCRIBING,entry.copiesLeft(),pendingReadyAt-now,
                    Map.of(),seconds,entry.discoverer(),copiesToday>=dailyCopies);
            }
            if (entry.copiesLeft()>0) {
                return new ScriptoriumCard(ScriptoriumState.AVAILABLE,entry.copiesLeft(),0,
                    price(entry.book(),anvilCost),seconds,entry.discoverer(),copiesToday>=dailyCopies);
            }
            return new ScriptoriumCard(ScriptoriumState.NEEDS_SAMPLE,0,0,Map.of(),seconds,
                entry.discoverer(),copiesToday>=dailyCopies);
        }
        ScriptoriumBadge describeBadge(long usedSlots,Map<String,Long> pendingWork,long now) {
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
            return new ScriptoriumBadge(usedSlots,slots,active,ready,active>0?soonest:0);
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
        var entry=store.catalogEntry(pool,book);
        if (entry!=null && entry.copiesLeft()>0)
            throw new IllegalArgumentException("Ця книга вже є в каталозі. Залишилося копій: "+entry.copiesLeft()+".");
        // A book the settlement already knows stays welcome, whatever the lists say now.
        if (entry==null && !scriptorium.accepts(store.villageTrade(pool),book.enchantment()))
            throw new IllegalArgumentException("Тут такі книги не збирають. Їх приймає "
                +String.join(" або ",scriptorium.takenBy(book.enchantment()).stream().map(VillageTrade::village).toList())+".");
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
        if (sample.replaces()!=null) store.withdraw(pool,sample.replaces());
        store.addSample(pool,actor,name,book,scriptorium.copiesPerSample(),first?scriptorium.reputation(book,anvilCost):0,
            scriptorium.materials(),first?scriptorium.seconds():0);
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
        return store.startTranscription(null,pool,actor,book.enchantment(),book.level(),scriptorium.materials(),
            EMERALD,scriptorium.emeralds(book,anvilCost),scriptorium.seconds()).id();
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
