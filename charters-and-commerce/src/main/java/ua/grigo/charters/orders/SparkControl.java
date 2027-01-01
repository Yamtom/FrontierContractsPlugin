package ua.grigo.charters.orders;

import java.util.List;

/**
 * When to record the spark profile that shows what villagers cost after a week with the Scriptorium.
 * The baseline had the same number of players next to a village, so the recording waits for that as well.
 * tools/parse_spark_profile.py compares the two files.
 */
record SparkControl(int days,int players,int villagers,int minutes) {
    static final int TRIES=5;
    static final long PAUSE=30*60;
    /** A quick trip away does not spoil ten minutes; the comparison itself needs only four good ones. */
    private static final int GOOD_PERCENT=80;

    enum State { DONE, GIVEN_UP, NO_BOOK, TOO_EARLY, PAUSED, PLAYERS, VILLAGERS, READY }
    /** good of checks looks found the right players next to the village. No file means that nothing was recorded. */
    record Attempt(long startedAt,long finishedAt,int good,int checks,String file) {
        boolean worked() { return !file.isEmpty() && checks>0 && good*100L>=checks*(long)GOOD_PERCENT; }
    }

    long seconds() { return minutes*60L; }
    long earliest(long firstBook) { return firstBook+days*86400L; }
    boolean fits(int online,int near) { return online==players && near>=villagers; }
    String command() { return "spark profiler start --interval 3.7 --timeout "+seconds()+" --save-to-file"; }

    /** firstBook is 0 while nobody has brought one. */
    State state(long now,long firstBook,List<Attempt> attempts,int online,int near) {
        if (attempts.stream().anyMatch(Attempt::worked)) return State.DONE;
        if (attempts.size()>=TRIES) return State.GIVEN_UP;
        if (firstBook<=0) return State.NO_BOOK;
        if (now<earliest(firstBook)) return State.TOO_EARLY;
        if (!attempts.isEmpty() && now<attempts.getLast().finishedAt()+PAUSE) return State.PAUSED;
        if (online!=players) return State.PLAYERS;
        return near<villagers ? State.VILLAGERS : State.READY;
    }
}
