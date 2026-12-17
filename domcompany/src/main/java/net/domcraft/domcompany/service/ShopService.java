package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.CompanyStatus;
import net.domcraft.domcompany.model.LedgerKind;
import net.domcraft.domcompany.model.Perm;
import net.domcraft.domcompany.service.CompanyService.Ctx;
import net.domcraft.domcompany.storage.CompanyStorage;
import net.domcraft.domcompany.storage.ItemCodec;
import org.bukkit.inventory.ItemStack;

/**
 * 会社ショップ（小売業だけ）。看板やチェストは使わず GUI で売る（dupe の入口になりやすいため）。
 * 在庫は商品の行が持つ（倉庫とは別）。売上は会社口座へ入り、業種ごとの売上として日ごとに記録する。
 */
public final class ShopService {

    public record Listing(long id, long companyId, byte[] item, String label, BigDecimal price, int stock) {
    }

    public record Shop(Company company, List<Listing> listings) {
    }

    public record Bought(long companyId, String display, Listing listing, int amount, BigDecimal total) {
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final CompanyService companies;
    private final String table;
    private final String sales;

    public ShopService(Settings settings, CompanyStorage st, CompanyService companies) {
        this.settings = settings;
        this.st = st;
        this.companies = companies;
        this.table = st.prefix + "shop";
        this.sales = st.prefix + "sales";
    }

    private List<Listing> listings(Connection c, long companyId) throws SQLException {
        return st.list(c, "SELECT * FROM " + table + " WHERE company_id = ? ORDER BY id",
                rs -> new Listing(rs.getLong("id"), rs.getLong("company_id"), rs.getBytes("item"), rs.getString("label"),
                        rs.getBigDecimal("price"), rs.getInt("stock")), companyId);
    }

    /** 並べられる商品の種類の数。 */
    public int capacity(Company co) {
        return settings.shopRows(co.level(), co.industry());
    }

    private Listing listing(Connection c, long id, boolean lock) throws SQLException {
        return st.one(c, "SELECT * FROM " + table + " WHERE id = ?" + (lock ? " FOR UPDATE" : ""),
                rs -> new Listing(rs.getLong("id"), rs.getLong("company_id"), rs.getBytes("item"), rs.getString("label"),
                        rs.getBigDecimal("price"), rs.getInt("stock")), id);
    }

    private Ctx staff(Connection c, UUID actor, String tag) throws SQLException {
        Ctx x = companies.ctx(c, actor, tag, true);
        if (!x.can(Perm.SHOP)) {
            throw new CompanyException(x.rankName(x.me().rank()) + " には品出しの権限がありません。");
        }
        return x;
    }

    /** 品出し。stack は本人の手元から取り出し済み。失敗したら呼ぶ側が返す。 */
    public String stock(UUID actor, String tag, ItemStack stack, BigDecimal price) throws SQLException {
        ItemStack template = stack.clone();
        template.setAmount(1);
        byte[] item = ItemCodec.encodeOne(stack);
        String label = ItemCodec.describe(stack);
        int amount = stack.getAmount();
        return st.db.tx(c -> {
            Ctx x = staff(c, actor, tag);
            for (Listing l : listings(c, x.co().id())) {
                if (ItemCodec.decodeOne(l.item()).isSimilar(template)) {
                    st.exec(c, "UPDATE " + table + " SET stock = stock + ?" + (price == null ? "" : ", price = ?") + " WHERE id = ?",
                            price == null ? new Object[] {amount, l.id()} : new Object[] {amount, price, l.id()});
                    return "#" + l.id() + " " + l.label() + " に " + amount + " 個補充しました（在庫 " + (l.stock() + amount) + "）。";
                }
            }
            if (price == null) {
                throw new CompanyException("新しい商品には値段が要ります: /company shop add <1個の値段>");
            }
            int max = capacity(x.co());
            if (listings(c, x.co().id()).size() >= max) {
                throw new CompanyException("商品は " + max + " 種類までです（会社レベルと業種で増えます）。");
            }
            long id = st.insert(c, "INSERT INTO " + table + " (company_id, item, label, price, stock) VALUES (?, ?, ?, ?, ?)",
                    x.co().id(), item, label, price, amount);
            return "#" + id + " " + label + " を 1個 " + Money.format(price) + " で " + amount + " 個並べました。";
        });
    }

    /** 品を下げる。返す品の見本と個数を返す。 */
    public Object[] unstock(UUID actor, String tag, long id, int amount) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = staff(c, actor, tag);
            Listing l = listing(c, id, true);
            if (l == null || l.companyId() != x.co().id()) {
                throw new CompanyException("自社の商品に #" + id + " はありません。");
            }
            int n = amount <= 0 ? l.stock() : Math.min(amount, l.stock());
            if (n <= 0) {
                throw new CompanyException("在庫がありません。");
            }
            if (n == l.stock() && amount <= 0) {
                st.exec(c, "DELETE FROM " + table + " WHERE id = ?", id);
            } else {
                st.exec(c, "UPDATE " + table + " SET stock = stock - ? WHERE id = ?", n, id);
            }
            return new Object[] {l.item(), n};
        });
    }

    public String setPrice(UUID actor, String tag, long id, BigDecimal price) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = staff(c, actor, tag);
            Listing l = listing(c, id, true);
            if (l == null || l.companyId() != x.co().id()) {
                throw new CompanyException("自社の商品に #" + id + " はありません。");
            }
            st.exec(c, "UPDATE " + table + " SET price = ? WHERE id = ?", price, id);
            return "#" + id + " " + l.label() + " を 1個 " + Money.format(price) + " にしました。";
        });
    }

    public Shop shop(String tag) throws SQLException {
        return st.db.read(c -> {
            Company co = st.companyByTag(c, tag.toUpperCase(Locale.ROOT));
            if (co == null) {
                throw new CompanyException("タグ " + tag + " の会社はありません。");
            }
            return new Shop(co, listings(c, co.id()));
        });
    }

    /** 買う。代金は呼ぶ側が本人から引いてある。値段が変わっていたら失敗させる（引いた額と合わなくなる）。 */
    public Bought buy(UUID buyer, long id, int amount, BigDecimal unitPrice, long now) throws SQLException {
        return st.db.tx(c -> {
            Listing l = listing(c, id, true);
            if (l == null) {
                throw new CompanyException("その商品はもうありません。");
            }
            Company co = st.company(c, l.companyId(), true);
            if (co.status() != CompanyStatus.ACTIVE || co.suspended(now)) {
                throw new CompanyException(co.display() + " のショップはいま営業していません。");
            }
            if (l.price().compareTo(unitPrice) != 0) {
                throw new CompanyException("値段が変わりました（いま 1個 " + Money.format(l.price()) + "）。開き直してください。");
            }
            if (l.stock() < amount) {
                throw new CompanyException("在庫が足りません（残り " + l.stock() + " 個）。");
            }
            st.exec(c, "UPDATE " + table + " SET stock = stock - ? WHERE id = ?", amount, id);
            BigDecimal total = l.price().multiply(BigDecimal.valueOf(amount));
            st.moveMoney(c, co, total, now, buyer, LedgerKind.SALE, l.label() + " ×" + amount);
            String day = LocalDate.ofInstant(Instant.ofEpochMilli(now), settings.zone).toString();
            st.exec(c, "INSERT INTO " + sales + " (company_id, day, amount) VALUES (?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE amount = amount + VALUES(amount)", co.id(), day, total);
            return new Bought(co.id(), co.display(), l, amount, total);
        });
    }
}
