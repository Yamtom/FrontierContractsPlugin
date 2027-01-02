package ua.grigo.charters.orders;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Requests whose reward does not come from the fund: expeditions from the board and errands from a wandering trader.
 * A fund holds wood, stone and bread, so it could never pay for a trip that is worth the risk.
 */
record Ventures(Map<String,Tier> tiers,Expeditions expeditions,Courier courier,Map<VillageTrade,List<Book>> books) {
    /** How far a player has to go for a material. Everything that is not listed is found near home. */
    enum Tier {
        LOCAL("Місцеве",1), JOURNEY("Подорож",2), EXPEDITION("Експедиція",3), LEGEND("Легенда",4);
        final String title;
        final int stars;
        Tier(String title,int stars) { this.title=title; this.stars=stars; }
        String label() { return "★".repeat(stars)+"☆".repeat(values().length-stars)+" "+title; }
    }

    /** dragon: needs the End, so nobody is asked before the dragon has fallen. book: a book of the local school on top. */
    record Card(String id,String title,String target,int goal,String reward,int amount,int hours,int reputation,
                boolean book,boolean dragon,String reason) {
        Spec spec(String prefix) {
            return new Spec(prefix+title,Spec.Kind.SUPPLY,target,"","",goal,reward,amount,hours,false,reason);
        }
    }
    /** everySeconds: between two expeditions of one player, whatever the settlement. */
    record Expeditions(long everySeconds,Map<Tier,Integer> minRank,List<Card> cards) {
        static final Expeditions NONE=new Expeditions(0,Map.of(),List.of());
        boolean enabled() { return !cards.isEmpty(); }
    }
    /** everySeconds: between two errands of one player. reach: blocks from the trader to the bell of the village. */
    record Courier(long everySeconds,int reach,List<Card> cards) {
        static final Courier NONE=new Courier(0,0,List.of());
        boolean enabled() { return !cards.isEmpty(); }
    }
    static final Ventures NONE=new Ventures(Map.of(),Expeditions.NONE,Courier.NONE,Map.of());

    Ventures {
        tiers=Map.copyOf(tiers);
        var copy=new EnumMap<VillageTrade,List<Book>>(VillageTrade.class);
        books.forEach((trade,list)->copy.put(trade,List.copyOf(list)));
        books=Map.copyOf(copy);
    }

    Tier tier(String item) { return tiers.getOrDefault(item,Tier.LOCAL); }

    /** A card on offer. Its terms name the book on top, if there is one. */
    record Offer(RequestKind kind,Tier tier,Spec spec,OrderStore.Terms terms) {}

    /** The reward in proportion to what the goods are worth; unchanged if either of them has no price. */
    static int fairReward(ItemValues values,String target,int goal,String reward,int amount,int mostPercent) {
        Integer good=values.unit(target), pay=values.unit(reward);
        return good==null || pay==null || pay<1 ? amount
            : (int)Math.clamp((long)good*goal*mostPercent/100/pay,1,amount);
    }

    /** Well spread, so that neighbouring days, players and villages do not draw the same card. */
    private static long mix(long value) {
        value=(value^(value>>>30))*0xBF58476D1CE4E5B9L;
        value=(value^(value>>>27))*0x94D049BB133111EBL;
        return value^(value>>>31);
    }

    /** The book of the local school that goes with this request, or "" if the school has none. */
    String book(VillageTrade trade,long seed) {
        var list=trade==null?null:books.get(trade);
        return list==null || list.isEmpty() ? "" : list.get((int)Math.floorMod(mix(seed),(long)list.size())).asCopy().key();
    }

    private static final long DAY=86400;

    /** Seconds until this player may set out again; 0 when they may. An open expedition counts as not being home. */
    long expeditionWait(OrderStore store,String actor) throws SQLException {
        long last=store.lastAsked(actor,RequestKind.EXPEDITION);
        return last==0?0:Math.max(0,last+expeditions.everySeconds()-store.time());
    }

    /** One card for every tier the player's rank opens here. The choice moves on once a day. */
    List<Offer> expeditions(OrderStore store,String pool,String actor,boolean dragon) throws SQLException {
        if (!expeditions.enabled() || !OrderEngine.isVillagePool(pool) || !store.isSettlement(pool)) return List.of();
        int rank=store.rankIndex(pool,actor);
        if (rank<1 || store.trustPause(pool,actor)>0 || store.openRequest(actor,RequestKind.EXPEDITION)!=null
            || expeditionWait(store,actor)>0) return List.of();
        var trade=store.villageTrade(pool);
        long day=store.time()/DAY;
        var offers=new ArrayList<Offer>(3);
        for (var tier:Tier.values()) {
            if (tier==Tier.LOCAL || rank<expeditions.minRank().getOrDefault(tier,1)) continue;
            var cards=expeditions.cards().stream().filter(card->tier(card.target())==tier && (dragon || !card.dragon())).toList();
            if (cards.isEmpty()) continue;
            // The start is the player's own, and then the list goes round without repeats.
            long start=mix(pool.hashCode()*31L+actor.hashCode()+tier.ordinal());
            var card=cards.get((int)Math.floorMod(start+day,(long)cards.size()));
            offers.add(new Offer(RequestKind.EXPEDITION,tier,card.spec("Експедиція: "),
                new OrderStore.Terms(card.id(),card.reputation(),card.book()?book(trade,start+day):"","")));
        }
        return offers;
    }
    /** The lowest rank that opens something new after this one, with what it opens; null when there is nothing left. */
    Map.Entry<Tier,Integer> nextTier(int rank) {
        return expeditions.enabled() ? expeditions.minRank().entrySet().stream().filter(entry->entry.getValue()>rank)
            .min(Map.Entry.comparingByValue()).orElse(null) : null;
    }

    Long accept(OrderStore store,String pool,String actor,boolean dragon,Offer offer) throws SQLException {
        if (!expeditions(store,pool,actor,dragon).contains(offer)) return null;
        return store.publishPersonal(pool,actor,offer.kind(),offer.spec(),offer.terms());
    }

    /** What a trader has to say: an errand, or why there is none. */
    record Errand(Offer offer,String refusal) {}

    /** Nobody orders from afar what the village makes itself, or what its storehouse has no room for. */
    Errand errand(OrderStore store,OrderEngine engine,String pool,String actor,String trader) throws SQLException {
        if (!courier.enabled()) return new Errand(null,"Торговець нікуди не поспішає.");
        if (pool==null || !store.isSettlement(pool))
            return new Errand(null,"Торговець не знає тут жодного села. Відкрий дошку найближчого дзвона й повернися.");
        if (store.sourceUsed(trader)) return new Errand(null,"Цей торговець уже знайшов кур’єра.");
        if (store.openRequest(actor,RequestKind.COURIER)!=null) return new Errand(null,"Спершу заверши попереднє доручення торговця.");
        long last=store.lastAsked(actor,RequestKind.COURIER), wait=last==0?0:last+courier.everySeconds()-store.time();
        if (wait>0) return new Errand(null,"Торговці вже довірили тобі доручення. Наступне — через "+OrderRotation.formatDuration(wait)+".");
        if (store.trustPause(pool,actor)>0)
            return new Errand(null,"Село ще пам’ятає невиконане замовлення. Торговець шукає когось іншого.");
        if (store.requestOpenAt(pool,RequestKind.COURIER)) return new Errand(null,"Термінове замовлення для цього села вже хтось виконує.");
        var local=engine.localGoods(store,pool);
        long seed=mix(trader.hashCode());
        int kinds=courier.cards().size(), first=(int)Math.floorMod(seed,(long)kinds);
        for (int i=0;i<kinds;i++) {
            var card=courier.cards().get((first+i)%kinds);
            if (local.contains(card.target()) || engine.room(store,pool,card.target()).free()<card.goal()) continue;
            return new Errand(new Offer(RequestKind.COURIER,tier(card.target()),card.spec("Кур’єр: "),
                new OrderStore.Terms(card.id(),card.reputation(),card.book()?book(store.villageTrade(pool),seed):"",trader)),"");
        }
        return new Errand(null,"Комори цього села повні, термінового замовлення немає.");
    }
    Long acceptErrand(OrderStore store,OrderEngine engine,String pool,String actor,String trader,Offer offer) throws SQLException {
        if (!offer.equals(errand(store,engine,pool,actor,trader).offer())) return null;
        return store.publishPersonal(pool,actor,offer.kind(),offer.spec(),offer.terms());
    }
}
