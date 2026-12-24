package ua.grigo.charters.orders;

record Spec(String title, Kind kind, String target, String origin, String destination, int goal,
            String reward, int amount, int hours, boolean team) {
    Spec(String title, Kind kind, String target, String origin, String destination, int goal,
         String reward, int amount, int hours) {
        this(title,kind,target,origin,destination,goal,reward,amount,hours,false);
    }
    enum Kind { SUPPLY, CRAFT, DELIVER, EXPLORE, HUNT, FISH }
    boolean itemSubmission() { return kind == Kind.SUPPLY || kind == Kind.CRAFT || target.startsWith("ITEM:"); }
    String itemKey() { return target.startsWith("ITEM:") ? target.substring(5) : target; }
    Spec {
        if (team && (kind!=Kind.DELIVER || goal<2)) throw new IllegalArgumentException("Командна доставка потребує щонайменше двох предметів.");
        if (title.isBlank() || goal < 1 || amount < 1 || hours < 1)
            throw new IllegalArgumentException("Назва, ціль, фонд і строк мають бути задані.");
    }
}
