package ua.grigo.charters.orders;

record Spec(String title, Kind kind, String target, String origin, String destination, int goal,
            String reward, int amount, int hours, boolean team, String reason) {
    Spec(String title, Kind kind, String target, String origin, String destination, int goal,
         String reward, int amount, int hours, boolean team) {
        this(title,kind,target,origin,destination,goal,reward,amount,hours,team,"");
    }
    Spec(String title, Kind kind, String target, String origin, String destination, int goal,
         String reward, int amount, int hours) {
        this(title,kind,target,origin,destination,goal,reward,amount,hours,false);
    }
    enum Kind { SUPPLY, CRAFT, DELIVER, EXPLORE, HUNT, FISH, LIGHT }
    boolean itemSubmission() { return kind == Kind.SUPPLY || kind == Kind.CRAFT || target.startsWith("ITEM:"); }
    String itemKey() { return target.startsWith("ITEM:") ? target.substring(5) : target; }
    Spec resized(String title,int goal,String reward,int amount,int hours) {
        return new Spec(title,kind,target,origin,destination,goal,reward,amount,hours,team,reason);
    }
    /** The same terms for another reason; an empty one leaves the configured reason. */
    Spec because(String line) {
        return line.isEmpty() ? this : new Spec(title,kind,target,origin,destination,goal,reward,amount,hours,team,line);
    }
    private static final java.util.regex.Pattern SPACE = java.util.regex.Pattern.compile("(?U)\\s+");
    static String shortReason(String text) {
        if (text==null || text.isEmpty()) return "";
        String line=SPACE.matcher(text).replaceAll(" ").strip();
        return line.codePointCount(0,line.length())<=48 ? line : line.substring(0,line.offsetByCodePoints(0,47)).stripTrailing()+"…";
    }
    Spec {
        reason=shortReason(reason);
        if (team && (kind!=Kind.DELIVER || goal<2)) throw new IllegalArgumentException("Командна доставка потребує щонайменше двох предметів.");
        if (title.isBlank() || goal < 1 || amount < 1 || hours < 1)
            throw new IllegalArgumentException("Назва, ціль, фонд і строк мають бути задані.");
    }
}
