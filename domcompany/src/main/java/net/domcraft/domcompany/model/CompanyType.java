package net.domcraft.domcompany.model;

import java.util.Locale;

/** 会社の形。株は第3段で法人にだけ付く。 */
public enum CompanyType {
    SOLE("個人事業", "個人", "sole"),
    CORPORATION("法人", "法人", "corp");

    private final String label;
    private final String shortLabel;
    private final String key;

    CompanyType(String label, String shortLabel, String key) {
        this.label = label;
        this.shortLabel = shortLabel;
        this.key = key;
    }

    public String label() {
        return label;
    }

    public String key() {
        return key;
    }

    public static CompanyType parse(String text) {
        if (text == null) {
            return null;
        }
        String raw = text.trim();
        String t = raw.toLowerCase(Locale.ROOT);
        if (raw.equals("株式")) {
            return CORPORATION;
        }
        for (CompanyType c : values()) {
            if (c.label.equals(raw) || c.shortLabel.equals(raw) || c.key.equals(t) || c.name().equalsIgnoreCase(t)) {
                return c;
            }
        }
        return null;
    }
}
