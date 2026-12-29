package ua.grigo.charters.orders;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * One timed round of the carpentry A/B playtest, measured from the ledger. Times are seconds from the start of the
 * round, -1 for what did not happen. other is when the group first gave the taiga village a second material:
 * only taiga has the workshop, so a delivery elsewhere says nothing about it.
 */
record Playtest(long id,String variant,long elapsed,List<Tester> testers,long other,long batches,long ready) {
    static final long SECONDS=900;
    private static final long NEVER=SECONDS+1;
    record Tester(String name,long board,long first,long closed,long returned,long next,long needs,long villages) {
        /** A row of the observation table in docs/ORDER-ALPHA-PLAYTEST.uk.md; the last two cells are the host's. */
        String row(String variant) {
            return "| "+name+" | "+variant+" | "+time(board)+" / "+time(first)+" / "+time(closed)
                +" | "+time(returned)+" / "+time(next)+" | "+needs+" / "+villages+" | | |";
        }
    }
    /** medianFirstHandIn counts a tester who never handed anything in as slower than everyone who did. */
    record VariantSummary(String variant,int pairs,int rounds,int secondMaterialRounds,long medianFirstHandIn,
                          int handedIn,int testers,double avgNeeds,double avgVillages) {
        double p() { return rounds==0 ? 0.0 : (double)secondMaterialRounds/rounds; }
        String line() {
            return "Варіант "+variant+": пар="+pairs
                +" · P="+secondMaterialRounds+"/"+rounds+" ("+Math.round(p()*100)+"%)"
                +" · медіана T1="+(medianFirstHandIn>SECONDS?">"+SECONDS:time(medianFirstHandIn))+" с (здали "+handedIn+" з "+testers+")"
                +" · потреб="+String.format(Locale.ROOT,"%.1f",avgNeeds)
                +" · сіл="+String.format(Locale.ROOT,"%.1f",avgVillages);
        }
    }
    record Summary(VariantSummary a,VariantSummary b,List<Playtest> rounds) {
        String verdict() {
            if (a.pairs()<2 || b.pairs()<2) {
                return "Для висновку потрібно щонайменше по 2 різні пари на A і B (зараз A="
                    +a.pairs()+", B="+b.pairs()+").";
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
    /** A round that is still running would count as a pair that never came back. */
    static Summary summarize(List<Playtest> allRounds) {
        var finished=allRounds.stream().filter(Playtest::over).toList();
        return new Summary(summarizeVariant("A",finished),summarizeVariant("B",finished),finished);
    }
    /** Which session this is for its testers: the first one is also their first look at the board. */
    static int session(List<Playtest> rounds,int index) {
        var names=rounds.get(index).testers.stream().map(Tester::name).toList();
        return 1+(int)rounds.subList(0,index).stream()
            .filter(earlier->earlier.testers.stream().anyMatch(tester->names.contains(tester.name))).count();
    }
    private static VariantSummary summarizeVariant(String variant,List<Playtest> allRounds) {
        int rounds=0, second=0, testerCount=0, handedIn=0;
        var pairs=new HashSet<Set<String>>();
        long needsSum=0, villagesSum=0;
        var firsts=new ArrayList<Long>();
        for (var r:allRounds) {
            if (!variant.equalsIgnoreCase(r.variant())) continue;
            rounds++;
            pairs.add(Set.copyOf(r.testers().stream().map(Tester::name).toList()));
            if (r.other()>=0) second++;
            for (var t:r.testers()) {
                testerCount++;
                needsSum+=t.needs();
                villagesSum+=t.villages();
                if (t.first()>=0) handedIn++;
                firsts.add(t.first()>=0 ? t.first() : NEVER);
            }
        }
        long median=-1;
        if (!firsts.isEmpty()) {
            Collections.sort(firsts);
            int mid=firsts.size()/2;
            median=firsts.size()%2==1 || firsts.get(mid)==NEVER ? firsts.get(mid) : (firsts.get(mid-1)+firsts.get(mid))/2;
        }
        double avgNeeds=testerCount==0 ? 0.0 : (double)needsSum/testerCount;
        double avgVillages=testerCount==0 ? 0.0 : (double)villagesSum/testerCount;
        return new VariantSummary(variant,pairs.size(),rounds,second,median,handedIn,testerCount,avgNeeds,avgVillages);
    }
    boolean over() { return elapsed>=SECONDS; }
    static String time(long seconds) { return seconds<0 ? "—" : Long.toString(seconds); }
}
