package net.domcraft.domcompany.model;

import java.util.UUID;

/**
 * 株やお金の持ち主。プレイヤー（P:uuid）か会社（C:id）。DB には key() の文字列で持つ。
 * 会社が持つ自社の株は自己株式（議決権・配当なし）。
 */
public record Holder(UUID player, long company) {

    public static Holder player(UUID uuid) {
        return new Holder(uuid, 0);
    }

    public static Holder company(long id) {
        return new Holder(null, id);
    }

    public boolean isPlayer() {
        return player != null;
    }

    public boolean isCompany() {
        return player == null;
    }

    public String key() {
        return isPlayer() ? "P:" + player : "C:" + company;
    }

    public static Holder parse(String key) {
        if (key == null || key.length() < 3) {
            throw new IllegalArgumentException("持ち主の形式が不正です: " + key);
        }
        if (key.startsWith("P:")) {
            return player(UUID.fromString(key.substring(2)));
        }
        if (key.startsWith("C:")) {
            return company(Long.parseLong(key.substring(2)));
        }
        throw new IllegalArgumentException("持ち主の形式が不正です: " + key);
    }

    @Override
    public String toString() {
        return key();
    }
}
