package net.domcraft.domcompany.model;

import java.util.Locale;

/** 幹部以下に会社ごとに配る権限。社長・副社長（と社長代行）は常に全権。 */
public enum Perm {
    DEPOSIT("入金", "deposit"),
    WITHDRAW("出金", "withdraw"),
    INVITE("招待", "invite"),
    KICK("除名", "kick"),
    PROMOTE("階級変更", "promote"),
    VIEW_LOG("台帳の閲覧", "log"),
    DELIVER("納品", "deliver"),
    SHOP("ショップの品出し", "shop");

    private final String label;
    private final String key;

    Perm(String label, String key) {
        this.label = label;
        this.key = key;
    }

    public String label() {
        return label;
    }

    public String key() {
        return key;
    }

    public int bit() {
        return 1 << ordinal();
    }

    public boolean in(int bits) {
        return (bits & bit()) != 0;
    }

    public static int bits(Perm... perms) {
        int b = 0;
        for (Perm p : perms) {
            b |= p.bit();
        }
        return b;
    }

    public static Perm parse(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim().toLowerCase(Locale.ROOT);
        for (Perm p : values()) {
            if (p.label.equals(text.trim()) || p.key.equals(t) || p.name().equalsIgnoreCase(t)) {
                return p;
            }
        }
        return null;
    }
}
