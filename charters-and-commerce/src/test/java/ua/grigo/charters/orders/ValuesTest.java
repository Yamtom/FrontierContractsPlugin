package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class ValuesTest {
    private static final Values TABLE=new Values(Map.of("COBBLESTONE",1,"OAK_LOG",3));
    private static final Project PLAN=new Project("Комора",0,List.of(
        new Project.Stage("Підмурок",Map.of("COBBLESTONE",64)),
        new Project.Stage("Дах",Map.of("COBBLESTONE",32,"OAK_LOG",16))));

    @Test void estimateAddsUpTheStagesThatAreLeft() {
        assertEquals(OptionalLong.of(144),TABLE.estimate(PLAN,0));
        assertEquals(OptionalLong.of(80),TABLE.estimate(PLAN,1));
        assertEquals(OptionalLong.of(0),TABLE.estimate(PLAN,2));
    }

    @Test void aMissingPriceGivesNoEstimateAtAll() {
        var partial=new Values(Map.of("COBBLESTONE",1));
        assertTrue(partial.estimate(PLAN,0).isEmpty());
        assertTrue(Values.NONE.estimate(PLAN,0).isEmpty());
    }
}
