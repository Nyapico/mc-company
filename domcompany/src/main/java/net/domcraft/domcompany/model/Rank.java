package net.domcraft.domcompany.model;

import java.util.Locale;

/** 階級。並び順がそのまま上下関係（上ほど偉い）。 */
public enum Rank {
    PRESIDENT("社長", "president"),
    VICE("副社長", "vice"),
    EXECUTIVE("幹部", "executive"),
    EMPLOYEE("平社員", "employee"),
    TRAINEE("見習い", "trainee");

    private final String label;
    private final String key;

    Rank(String label, String key) {
        this.label = label;
        this.key = key;
    }

    public String label() {
        return label;
    }

    public String key() {
        return key;
    }

    /** 社長・副社長。権限ビットを見ずに全権を持つ。 */
    public boolean isOfficer() {
        return this == PRESIDENT || this == VICE;
    }

    /** 権限ビットで動く階級（幹部以下）。 */
    public boolean isStaff() {
        return !isOfficer();
    }

    public boolean isAbove(Rank other) {
        return ordinal() < other.ordinal();
    }

    /** 日本語名・英語名のどちらでも受け付ける。見つからなければ null。 */
    public static Rank parse(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim().toLowerCase(Locale.ROOT);
        for (Rank r : values()) {
            if (r.label.equals(text.trim()) || r.key.equals(t) || r.name().equalsIgnoreCase(t)) {
                return r;
            }
        }
        return null;
    }
}
