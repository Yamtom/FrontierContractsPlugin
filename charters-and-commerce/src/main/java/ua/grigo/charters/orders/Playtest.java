package ua.grigo.charters.orders;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * One timed round of the carpentry A/B playtest, measured from the ledger. Times are seconds from the start of the
 * round, -1 for what did not happen. other is the first time the group gave a village a second material.
 */
record Playtest(long id,String variant,long elapsed,List<Tester> testers,long other,long batches,long ready) {
    static final long SECONDS=900;
    record Tester(String name,long board,long first,long closed,long returned,long next,long needs,long villages) {
        /** A row of the observation table in docs/ORDER-ALPHA-PLAYTEST.uk.md; the last two cells are the host's. */
        String row(String variant) {
            return "| "+name+" | "+variant+" | "+time(board)+" / "+time(first)+" / "+time(closed)
                +" | "+time(returned)+" / "+time(next)+" | "+needs+" / "+villages+" | | |";
        }
    }
    record VariantSummary(String variant,int rounds,int secondMaterialRounds,long medianFirstHandIn,
                          double avgNeeds,double avgVillages) {
        double p() { return rounds==0 ? 0.0 : (double)secondMaterialRounds/rounds; }
        String line() {
            return "Варіант "+variant+": пар="+rounds
                +" · P="+secondMaterialRounds+"/"+rounds+" ("+Math.round(p()*100)+"%)"
                +" · медіана T1="+time(medianFirstHandIn)+" с"
                +" · потреб="+String.format(Locale.ROOT,"%.1f",avgNeeds)
                +" · сіл="+String.format(Locale.ROOT,"%.1f",avgVillages);
        }
    }
    record Summary(VariantSummary a,VariantSummary b,List<Playtest> rounds) {
        String verdict() {
            if (a.rounds()<2 || b.rounds()<2) {
                return "Для висновку потрібно щонайменше по 2 раунди A і B (зараз A="
                    +a.rounds()+", B="+b.rounds()+").";
            }
            if (b.p()>=a.p()) {
                return "Критерій P_B >= P_A виконано ("
                    +b.secondMaterialRounds()+"/"+b.rounds()+" проти "
                    +a.secondMaterialRounds()+"/"+a.rounds()
                    +"); звірте усні відповіді U_B > U_A за протоколом.";
            }
            return "P_B < P_A ("
                +b.secondMaterialRounds()+"/"+b.rounds()+" проти "
                +a.secondMaterialRounds()+"/"+a.rounds()
                +"): перевірте batch-seconds або підказки дошки.";
        }
    }
    static Summary summarize(List<Playtest> allRounds) {
        return new Summary(summarizeVariant("A",allRounds),summarizeVariant("B",allRounds),List.copyOf(allRounds));
    }
    private static VariantSummary summarizeVariant(String variant,List<Playtest> allRounds) {
        int rounds=0, second=0, testerCount=0;
        long needsSum=0, villagesSum=0;
        var firsts=new ArrayList<Long>();
        for (var r:allRounds) {
            if (!variant.equalsIgnoreCase(r.variant())) continue;
            rounds++;
            if (r.other()>=0) second++;
            for (var t:r.testers()) {
                testerCount++;
                needsSum+=t.needs();
                villagesSum+=t.villages();
                if (t.first()>=0) firsts.add(t.first());
            }
        }
        long median=-1;
        if (!firsts.isEmpty()) {
            Collections.sort(firsts);
            int mid=firsts.size()/2;
            median=firsts.size()%2==1 ? firsts.get(mid) : (firsts.get(mid-1)+firsts.get(mid))/2;
        }
        double avgNeeds=testerCount==0 ? 0.0 : (double)needsSum/testerCount;
        double avgVillages=testerCount==0 ? 0.0 : (double)villagesSum/testerCount;
        return new VariantSummary(variant,rounds,second,median,avgNeeds,avgVillages);
    }
    boolean over() { return elapsed>=SECONDS; }
    static String time(long seconds) { return seconds<0 ? "—" : Long.toString(seconds); }
}
