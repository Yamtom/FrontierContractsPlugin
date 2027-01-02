package ua.grigo.charters.orders;

/** Who a personal order comes from. The code is what the personal table keeps, so it must not change. */
enum RequestKind {
    /** Paid from the fund and counted like any shared card. */
    ORDINARY(0,1),
    /** The elder's request: a reward from outside the fund and twice the reputation. */
    ELDER(1,2),
    /** A journey for rare materials. They leave with the expedition and never enter the storehouse. */
    EXPEDITION(2,1),
    /** An errand from a wandering trader for the village nearest to them. */
    COURIER(3,1);

    private final int code, reputation;
    RequestKind(int code,int reputation) { this.code=code; this.reputation=reputation; }

    int code() { return code; }
    /** How many times more one item counts here than on a shared card. */
    int reputation() { return reputation; }
    /** The reward appears from nowhere, so nothing is reserved and nothing goes back to the fund. */
    boolean minted() { return this!=ORDINARY; }
    /** Has its own pace, so the daily hand-in limit of a settlement leaves it alone. */
    boolean ownPace() { return this==EXPEDITION || this==COURIER; }

    static RequestKind of(int code) {
        for (var kind:values()) if (kind.code==code) return kind;
        throw new IllegalArgumentException("Невідомий вид особистого замовлення: "+code);
    }
}
