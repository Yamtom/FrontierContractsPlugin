package ua.grigo.charters.orders;

import java.util.List;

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
    boolean over() { return elapsed>=SECONDS; }
    static String time(long seconds) { return seconds<0 ? "—" : Long.toString(seconds); }
}
