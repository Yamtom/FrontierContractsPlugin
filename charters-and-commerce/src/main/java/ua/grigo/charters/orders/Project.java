package ua.grigo.charters.orders;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The building a settlement works on together. Players bring the materials through paid cards; what a stage needs is
 * kept apart from the fund and used up once the stage is complete.
 */
record Project(String title,int stockBonusPercent,List<Stage> stages,Project bakery,int voteAt,boolean placeBlocks) {
    Project(String title,int stockBonusPercent,List<Stage> stages,Project bakery,int voteAt) {
        this(title,stockBonusPercent,stages,bakery,voteAt,false);
    }
    Project(String title,int stockBonusPercent,List<Stage> stages) {
        this(title,stockBonusPercent,stages,null,0,false);
    }
    record Stage(String title,Map<String,Integer> needs) {}
    record PlaqueText(List<String> front,List<String> back) {}
    static final String STOREHOUSE="storehouse";
    static final String BAKERY="bakery";
    static final int SIGN_MAX_PX=90;
    static final Project NONE=new Project("",0,List.of());
    boolean enabled() { return !stages.isEmpty(); }
    /** Every material of the first stages together. */
    int total(int count) { return stages.stream().limit(count).flatMap(stage->stage.needs().values().stream()).mapToInt(Integer::intValue).sum(); }

    /** Approximate glyph advance width in pixels (including 1px kerning gap) for Minecraft's default sign font. */
    static int charWidthPx(char c) {
        return switch (c) {
            case 'i', 'l', '!', '.', ':', ';', '|', '\'', ',' -> 2;
            case 'I', 't', ' ', '[', ']', '·' -> 4;
            case 'f', 'k', '<', '>', '(', ')', '{', '}' -> 5;
            case 'W', 'M', '@', '~', 'Ж', 'Ш', 'Щ', 'Ю', 'Ф', 'Ы', 'ж', 'ш', 'щ', 'ю', 'ф', 'ы' -> 7;
            case '…' -> 6;
            default -> 6;
        };
    }

    static int signWidthPx(String s) {
        if (s == null || s.isEmpty()) return 0;
        int width = 0;
        for (int i = 0; i < s.length(); i++) {
            if (i > 0) width += 1;
            width += charWidthPx(s.charAt(i));
        }
        return width;
    }

    static String fitSignLine(String raw, int maxPx) {
        if (raw == null) return "";
        String s = raw.trim();
        if (signWidthPx(s) <= maxPx) return s;
        String ellipsis = "…";
        int end = s.length();
        while (end > 0 && signWidthPx(s.substring(0, end).trim() + ellipsis) > maxPx) {
            end--;
        }
        if (end == 0) return signWidthPx(ellipsis) <= maxPx ? ellipsis : "";
        return s.substring(0, end).trim() + ellipsis;
    }

    /** Formats all 4 front and 4 back lines of a project plaque so long Java, Bedrock, and Cyrillic names fit cleanly. */
    static PlaqueText formatPlaque(String projectTitle, int stage, int stages, String stageTitle,
                                   boolean done, List<String> contributorNames, int totalContributors) {
        var names = contributorNames == null ? List.<String>of() : contributorNames;
        var front = new ArrayList<String>(4);
        var back = new ArrayList<String>(4);
        front.add(fitSignLine(projectTitle, SIGN_MAX_PX));
        if (done) {
            if (names.isEmpty()) {
                front.add(fitSignLine("Збудовано!", SIGN_MAX_PX));
                front.add("");
                front.add(fitSignLine("ПКМ · деталі", SIGN_MAX_PX));
            } else {
                names.stream().limit(3).forEach(n -> front.add(fitSignLine(n, SIGN_MAX_PX)));
            }
            if (names.size() > 3) {
                int backNames = totalContributors > 7 ? 3 : 4;
                names.stream().skip(3).limit(backNames).forEach(n -> back.add(fitSignLine(n, SIGN_MAX_PX)));
                if (totalContributors > 7) back.add(fitSignLine("і ще " + (totalContributors - 6), SIGN_MAX_PX));
            }
        } else {
            front.add(fitSignLine("Етап " + (stage + 1) + " з " + stages, SIGN_MAX_PX));
            front.add(fitSignLine(stageTitle, SIGN_MAX_PX));
            front.add(fitSignLine("ПКМ · деталі", SIGN_MAX_PX));
        }
        while (front.size() < 4) front.add("");
        while (back.size() < 4) back.add("");
        return new PlaqueText(List.copyOf(front), List.copyOf(back));
    }
}
