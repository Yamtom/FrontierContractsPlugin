package ua.grigo.charters.orders;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class SettlementWatchTest {
    private static final String POOL="v-guard";
    private static final String SPONSOR="sponsor";
    private static final Instant START=Instant.parse("2027-01-01T00:00:00Z");
    private static final Services.Watch GUARD=new Services.Watch(8,4,24*3600);
    private static final Services SERVICES=new Services(0,null,List.of(),null,GUARD);
    @TempDir Path dir;

    private OrderStore open(int day) throws SQLException {
        return new OrderStore(dir.resolve("orders.db"),Clock.fixed(START.plusSeconds(day*86400L),ZoneOffset.UTC));
    }

    private static void tick(OrderStore store) throws SQLException {
        store.transaction(()->{SERVICES.watch(store,null,"system");return null;});
    }

    private static void expectNews(OrderStore store,Services.Watch.Event event) throws SQLException {
        assertEquals(List.of(new OrderStore.WatchNews(POOL,event)),store.transaction(()->store.takeWatchNews(SPONSOR)));
        assertFalse(store.hasWatchNews(SPONSOR));
        assertFalse(store.hasWatchNews("other"));
    }

    private static void prepare(OrderStore store,int bread) throws SQLException {
        store.transaction(()->{
            store.registerVillageTrade(POOL,VillageTrade.TAIGA);
            store.seed(POOL,"BREAD",bread);
            store.resolve(store.prepare(SPONSOR,"EMERALD",8),true);
            return null;
        });
    }

    @Test void hireRenewPauseAndResumeKeepOneStockChargePerShiftAfterRestart() throws Exception {
        try(var store=open(0)) {
            prepare(store,8);
            store.transaction(()->{store.hireWatch(POOL,SPONSOR,GUARD,0);return null;});
            assertEquals(Map.of(POOL,START.plusSeconds(86400).getEpochSecond()),store.activeWatch());
            assertEquals(0,store.quantity(SPONSOR,"EMERALD"));
            assertEquals(4,store.quantity(OrderStore.fund(POOL),"BREAD"));
            expectNews(store,Services.Watch.Event.STARTED);
            assertThrows(IllegalArgumentException.class,
                ()->store.transaction(()->{store.hireWatch(POOL,SPONSOR,GUARD,0);return null;}));
        }
        try(var store=open(3)) {
            tick(store);
            tick(store);
            assertEquals(Map.of(POOL,START.plusSeconds(4*86400).getEpochSecond()),store.activeWatch());
            assertEquals(0,store.quantity(OrderStore.fund(POOL),"BREAD"));
            expectNews(store,Services.Watch.Event.SUPPLIED);
        }
        try(var store=open(4)) {
            tick(store);
            tick(store);
            assertTrue(store.activeWatch().isEmpty());
            expectNews(store,Services.Watch.Event.PAUSED);
            tick(store);
            assertFalse(store.hasWatchNews(SPONSOR));
            store.transaction(()->{store.seed(POOL,"BREAD",4);return null;});
            tick(store);
            assertFalse(store.activeWatch().isEmpty());
            expectNews(store,Services.Watch.Event.RESUMED);
            var journal=store.latestJournal(POOL,12);
            assertEquals(1,journal.stream().filter(entry->entry.reason().equals("watch_hire")).count());
            assertEquals(3,journal.stream().filter(entry->entry.reason().equals("watch_shift")).count());
        }
    }

    @Test void rollbackRestoresTheFeeBreadAndNoticeAndAnOfflineSponsorSeesTheLatestState() throws Exception {
        try(var store=open(0)) {
            prepare(store,4);
            assertThrows(SQLException.class,()->store.transaction(()->{
                store.hireWatch(POOL,SPONSOR,GUARD,0);
                throw new SQLException("Rollback");
            }));
            assertNull(store.watchDuty(POOL));
            assertEquals(8,store.quantity(SPONSOR,"EMERALD"));
            assertEquals(4,store.quantity(OrderStore.fund(POOL),"BREAD"));
            assertFalse(store.hasWatchNews(SPONSOR));
            store.transaction(()->{store.hireWatch(POOL,SPONSOR,GUARD,0);return null;});
        }
        try(var store=open(1)) {
            tick(store);
            expectNews(store,Services.Watch.Event.PAUSED);
        }
    }

    @Test void aNewShiftDoesNotHideAnUnreadStartFromTheSponsorOrContributors() throws Exception {
        try(var store=open(0)) {
            prepare(store,8);
            store.transaction(()->{
                store.seed(POOL,"COBBLESTONE",2);
                var card=new Spec("Пшениця",Spec.Kind.SUPPLY,"WHEAT","","",2,"COBBLESTONE",2,48);
                long id=store.publish(POOL,card);
                store.resolve(store.prepare("contributor","WHEAT",1),true);
                store.contribute(id,"contributor",Spec.Kind.SUPPLY,1);
                store.hireWatch(POOL,SPONSOR,GUARD,86400);
                return null;
            });
            assertTrue(store.hasWatchNews("contributor"));
        }
        try(var store=open(1)) {
            tick(store);
            expectNews(store,Services.Watch.Event.STARTED);
            assertEquals(List.of(new OrderStore.WatchNews(POOL,Services.Watch.Event.STARTED)),
                store.transaction(()->store.takeWatchNews("contributor")));
        }
    }

    @Test void whoeverFedTheGolemHearsThatItLeft() throws Exception {
        long week=7*86400;
        try(var store=open(0)) {
            prepare(store,4);
            store.transaction(()->{
                store.resolve(store.prepare("baker","BREAD",3),true);
                store.fund("baker",POOL,"BREAD",3,512);
                store.resolve(store.prepare("farmer","WHEAT",1),true);
                store.fund("farmer",POOL,"WHEAT",1,512);
                store.hireWatch(POOL,SPONSOR,GUARD,week);
                store.takeWatchNews("baker");
                return null;
            });
        }
        try(var store=open(1)) {
            store.transaction(()->{store.upkeepWatch(GUARD,week);return null;});
            assertEquals(List.of(new OrderStore.WatchNews(POOL,Services.Watch.Event.PAUSED)),
                store.transaction(()->store.takeWatchNews("baker")));
            assertFalse(store.hasWatchNews("farmer"));
        }
        try(var store=open(9)) {
            store.transaction(()->{store.seed(POOL,"BREAD",1);store.upkeepWatch(GUARD,week);return null;});
            // A loaf given longer ago than the news audience lasts no longer counts.
            assertFalse(store.hasWatchNews("baker"));
        }
    }

    @Test void aColumnLeftByAnExperimentalBuildDoesNotStopHiring() throws Exception {
        try(var store=open(0)) { prepare(store,8); }
        try(var db=java.sql.DriverManager.getConnection("jdbc:sqlite:"+dir.resolve("orders.db")); var statement=db.createStatement()) {
            statement.execute("ALTER TABLE village_watch ADD COLUMN golem_uuid TEXT NOT NULL DEFAULT ''");
        }
        try(var store=open(0)) {
            store.transaction(()->{
                store.hireWatch(POOL,SPONSOR,GUARD,0);
                store.adoptPool(POOL,"v-guard-merged");
                return null;
            });
            assertTrue(store.activeWatch().containsKey("v-guard-merged"));
        }
    }

    @Test void watchEventMessagesContainNoHiddenNumbersOrPercentages() {
        for (var event:Services.Watch.Event.values()) {
            assertFalse(event.message.isBlank(),event.name());
            assertFalse(event.message.matches(".*[0-9%].*"),event.name()+": "+event.message);
        }
    }

    @Test void adoptPoolMovesWatchDutyAndUnreadWatchNews() throws Exception {
        String targetPool="v-guard-merged";
        try(var store=open(0)) {
            prepare(store,4);
            store.transaction(()->{
                store.hireWatch(POOL,SPONSOR,GUARD,0);
                store.adoptPool(POOL,targetPool);
                return null;
            });
            assertNull(store.watchDuty(POOL));
            assertNotNull(store.watchDuty(targetPool));
            assertEquals(SPONSOR,store.watchDuty(targetPool).sponsor());
            assertTrue(store.activeWatch().containsKey(targetPool));
            assertFalse(store.activeWatch().containsKey(POOL));
            assertEquals(List.of(new OrderStore.WatchNews(targetPool,Services.Watch.Event.STARTED)),
                store.transaction(()->store.takeWatchNews(SPONSOR)));
        }
    }
}
