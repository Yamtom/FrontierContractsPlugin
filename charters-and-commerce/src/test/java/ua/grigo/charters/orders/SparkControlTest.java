package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;
import static ua.grigo.charters.orders.SparkControl.State.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SparkControlTest {
    private static final SparkControl RULES=new SparkControl(7,2,5,10);
    private static final long BOOK=1798822617, DUE=BOOK+7*86400;
    private static final SparkControl.Attempt GOOD=new SparkControl.Attempt(DUE,DUE+630,110,120,"a.sparkprofile");
    private static final SparkControl.Attempt LEFT=new SparkControl.Attempt(DUE,DUE+630,95,120,"a.sparkprofile");
    private static final SparkControl.Attempt NO_FILE=new SparkControl.Attempt(DUE,DUE+720,120,120,"");
    @TempDir Path dir;

    private static SparkControl.State at(long now,int online,int near,SparkControl.Attempt... attempts) {
        return RULES.state(now,BOOK,List.of(attempts),online,near);
    }

    @Test void waitsAWeekFromTheFirstBookForTheSamePlayersNextToAVillage() {
        assertEquals(NO_BOOK,RULES.state(DUE,0,List.of(),2,14));
        assertEquals(TOO_EARLY,at(DUE-1,2,14));
        assertEquals("2027-01-08T16:56:57Z",Instant.ofEpochSecond(RULES.earliest(BOOK)).toString());
        assertEquals(READY,at(DUE,2,14));
        assertEquals(READY,at(DUE,2,5));
        assertEquals(VILLAGERS,at(DUE,2,4));
        assertEquals(PLAYERS,at(DUE,1,14));
        assertEquals(PLAYERS,at(DUE,3,14),"the baseline is compared by minutes with exactly as many players");
    }

    @Test void recordsOnceAndRetriesAFailedRecordingLaterButNotForever() {
        assertEquals(DONE,at(DUE+700,2,14,GOOD));
        assertEquals(DONE,at(DUE+9999,2,14,LEFT,GOOD));
        for (var failed:List.of(LEFT,NO_FILE)) {
            assertFalse(failed.worked());
            assertEquals(PAUSED,at(failed.finishedAt()+SparkControl.PAUSE-1,2,14,failed));
            assertEquals(READY,at(failed.finishedAt()+SparkControl.PAUSE,2,14,failed));
        }
        assertEquals(GIVEN_UP,RULES.state(DUE+99999,BOOK,Collections.nCopies(SparkControl.TRIES,NO_FILE),2,14));
    }

    @Test void theCommandIsTheOneTheComparisonWasMadeFor() {
        assertEquals("spark profiler start --interval 3.7 --timeout 600 --save-to-file",RULES.command());
    }

    @Test void attemptsSurviveARestartAndCanBeForgotten() throws Exception {
        var clock=Clock.fixed(Instant.ofEpochSecond(BOOK),ZoneOffset.UTC);
        try (var store=new OrderStore(dir.resolve("orders.db"),clock)) {
            assertEquals(0,store.firstBook());
            store.transaction(()->{
                store.registerSettlement("v-a");
                store.seed("v-a","PAPER",1);
                store.resolve(store.prepare("p","PAPER",1),true);
                store.startTranscription("first","v-a","p","minecraft:mending",1,Map.of("PAPER",1),"EMERALD",0,60);
                store.saveSparkAttempt(NO_FILE);
                store.saveSparkAttempt(GOOD);
                return null;
            });
        }
        try (var store=new OrderStore(dir.resolve("orders.db"),clock)) {
            assertEquals(BOOK,store.firstBook());
            assertEquals(List.of(NO_FILE,GOOD),store.sparkAttempts());
            store.transaction(()->{store.forgetSparkAttempts();return null;});
            assertEquals(List.of(),store.sparkAttempts());
        }
    }

    @Test void theDefaultConfigMatchesTheProtocol() throws Exception {
        String config=Files.readString(Path.of("src/main/resources/config.yml")).replace("\r\n","\n");
        String section=config.substring(config.indexOf("\n  spark-control:"),config.indexOf("\n  delivery:"));
        for (String line:List.of("enabled: true","after-days: 7 ","players: 2 ","villagers: 5 ","minutes: 10"))
            assertTrue(section.contains("    "+line),line);
    }
}
