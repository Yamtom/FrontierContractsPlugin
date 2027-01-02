package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Numbers of orders.reputation and orders.personal are checked at start instead of being read as 0 or dropped. */
class ConfigBoundsTest {
    @Test void aWholeNumberInsideTheBoundsIsKept() {
        assertEquals(0,Bounds.whole(0,"orders.reputation.daily-limit",0,1_000_000));
        assertEquals(List.of(0,1,2),Bounds.wholeList(List.of(0,1,2),"orders.personal.special.amounts",0,2304));
    }

    @Test void negativeMissingAndNonIntegerNumbersStopTheStartAndNameTheSetting() {
        for (Object bad:new Object[]{-1,1.5,"64",null,1_000_001}) {
            var error=assertThrows(IllegalArgumentException.class,
                ()->Bounds.whole(bad,"orders.reputation.limit-per-rank",0,1_000_000),String.valueOf(bad));
            assertTrue(error.getMessage().contains("orders.reputation.limit-per-rank"));
        }
    }

    @Test void aListNeedsAtLeastOneEntryAndEveryEntryInsideTheBounds() {
        for (Object bad:new Object[]{null,32,List.of(),List.of(32,0),List.of(32,-64),Arrays.asList(32,"x")})
            assertThrows(IllegalArgumentException.class,
                ()->Bounds.wholeList(bad,"orders.personal.sizes",1,2304),String.valueOf(bad));
    }
}
