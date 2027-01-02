package ua.grigo.charters.orders;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What a settlement sells only to those it knows well: goods for a rank and books of the local school. It is paid and
 * made like any other service, so the emeralds still leave the game.
 */
record TrustShop(List<Ware> wares,Manuscripts manuscripts) {
    /** everySeconds: between two orders of the same player here, 0 for no such limit. */
    record Ware(Services.Good good,int rank,long everySeconds) {}
    /** Every book of the local school at a price that grows with its rarity and level. */
    record Manuscripts(int rank,int emeralds,int emeraldsPerCost,long seconds,long everySeconds,Map<VillageTrade,List<Book>> books) {}
    static final TrustShop NONE=new TrustShop(List.of(),null);

    private static final String BOOK_ID="manuscript";

    boolean enabled() { return !wares.isEmpty() || manuscripts!=null; }

    interface AnvilCost { int of(Book book); }

    /** Everything this settlement could sell to somebody, cheapest rank first. */
    List<Ware> offered(VillageTrade trade,AnvilCost cost) {
        var result=new ArrayList<>(wares);
        if (manuscripts!=null && trade!=null) for (var book:manuscripts.books().getOrDefault(trade,List.of())) {
            int price=manuscripts.emeralds()+manuscripts.emeraldsPerCost()*Math.max(1,cost.of(book))*book.level();
            // One ID for all of them: the pause between two orders is for the school, not for one title.
            result.add(new Ware(new Services.Good(BOOK_ID,"Рукопис місцевої школи",Map.of(),price,book.asCopy().key(),1,
                manuscripts.seconds()),manuscripts.rank(),manuscripts.everySeconds()));
        }
        result.sort(java.util.Comparator.comparingInt(Ware::rank));
        return List.copyOf(result);
    }

    static void check(OrderStore store,OrderEngine engine,Services services,String pool,String actor,Ware ware) throws SQLException {
        if (store.rankIndex(pool,actor)<ware.rank())
            throw new IllegalArgumentException("Це продають лише своїм. Потрібен ранг «"+rankName(store,ware.rank())+"».");
        long wait=store.serviceWait(pool,actor,ware.good().id(),ware.everySeconds());
        if (wait>0) throw new IllegalArgumentException("Таке замовлення тут приймуть через "+OrderRotation.formatDuration(wait)+".");
        services.checkGood(store,engine,pool,actor,ware.good());
    }
    static long order(OrderStore store,OrderEngine engine,Services services,String pool,String actor,Ware ware,HaulConfig haul) throws SQLException {
        check(store,engine,services,pool,actor,ware);
        return store.startService(pool,actor,ware.good().cheaper(Services.off(store,pool,actor,haul)));
    }
    static String rankName(OrderStore store,int rank) {
        var ranks=store.rules().ranks();
        return rank>=1 && rank<=ranks.size() ? ranks.get(rank-1).name() : String.valueOf(rank);
    }
}
