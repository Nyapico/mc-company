package net.domcraft.domcompany.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 業種。名前は会社が自由に付け、できることは項目ごとの「段」で決まる（0.8.0〜）。
 *
 * <p>段を上げるほど初期費用と週の維持費が高くなる（値段は {@code Settings} の industry 節）。
 * 小売・製造・金融は config に書いたひな形で、中身はカスタムと同じ段の組み合わせ。
 *
 * @param name    業種名（表示用。2〜16 文字）
 * @param shop    ショップ枠の追加（1段 = 1 チェスト = 27 枠）
 * @param vault   倉庫の追加ページ
 * @param buyback 買取表の追加（1段 = config の rows-per-step 行）
 * @param lease   借りられる区画の追加
 * @param bank    銀行（預金と貸付）。法人だけ
 */
public record Industry(String name, int shop, int vault, int buyback, int lease, boolean bank) {

    /** 項目。順番は画面とコマンドの並び。 */
    public enum Option {
        SHOP("shop", "ショップ", "ショップ枠 +1c（27枠）"),
        VAULT("vault", "倉庫", "倉庫 +1 ページ"),
        BUYBACK("buyback", "買取表", "買取表の行を追加"),
        LEASE("lease", "区画", "借りられる区画 +1"),
        BANK("bank", "銀行", "銀行（預金と貸付・法人だけ）");

        private final String key;
        private final String label;
        private final String step;

        Option(String key, String label, String step) {
            this.key = key;
            this.label = label;
            this.step = step;
        }

        public String key() {
            return key;
        }

        public String label() {
            return label;
        }

        /** 1段で何が増えるか。 */
        public String step() {
            return step;
        }

        public static Option parse(String text) {
            if (text == null) {
                return null;
            }
            String t = text.trim().toLowerCase(Locale.ROOT);
            for (Option o : values()) {
                if (o.key.equals(t) || o.label.equals(text.trim()) || o.name().equalsIgnoreCase(t)) {
                    return o;
                }
            }
            return null;
        }
    }

    public Industry {
        shop = Math.max(0, shop);
        vault = Math.max(0, vault);
        buyback = Math.max(0, buyback);
        lease = Math.max(0, lease);
    }

    /** 名前だけ（特典なし）。 */
    public static Industry plain(String name) {
        return new Industry(name, 0, 0, 0, 0, false);
    }

    public String label() {
        return name;
    }

    public int level(Option o) {
        return switch (o) {
            case SHOP -> shop;
            case VAULT -> vault;
            case BUYBACK -> buyback;
            case LEASE -> lease;
            case BANK -> bank ? 1 : 0;
        };
    }

    public Industry with(Option o, int lv) {
        return switch (o) {
            case SHOP -> new Industry(name, lv, vault, buyback, lease, bank);
            case VAULT -> new Industry(name, shop, lv, buyback, lease, bank);
            case BUYBACK -> new Industry(name, shop, vault, lv, lease, bank);
            case LEASE -> new Industry(name, shop, vault, buyback, lv, bank);
            case BANK -> new Industry(name, shop, vault, buyback, lease, lv > 0);
        };
    }

    public Industry named(String n) {
        return new Industry(n, shop, vault, buyback, lease, bank);
    }

    /** 段が1以上の項目の数（組み合わせの割増に使う）。 */
    public int kinds() {
        int n = 0;
        for (Option o : Option.values()) {
            if (level(o) > 0) {
                n++;
            }
        }
        return n;
    }

    /** 構成が同じか（名前は見ない）。 */
    public boolean sameOptions(Industry o) {
        return shop == o.shop && vault == o.vault && buyback == o.buyback && lease == o.lease && bank == o.bank;
    }

    /** 「ショップ+2・倉庫+1」のような短い説明。 */
    public String summary() {
        List<String> parts = new ArrayList<>();
        for (Option o : Option.values()) {
            int lv = level(o);
            if (lv > 0) {
                parts.add(o == Option.BANK ? o.label() : o.label() + "+" + lv);
            }
        }
        return parts.isEmpty() ? "特典なし" : String.join("・", parts);
    }
}
