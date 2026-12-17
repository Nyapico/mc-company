package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 * 買い取り（歩合給）。会社が品目と単価を決め、社員が納品すると会社口座からその場で支払われ、品は会社倉庫へ入る。
 *
 * <p>品の照合は isSimilar（PDC まで比べる）。素材だけで照合すると、カスタムアイテムが
 * バニラ素材として通ってしまう（料理の dupe と同じ形）。
 */
public final class BuybackService {

    public record Row(long id, long companyId, byte[] item, String label, BigDecimal price, int quota, int used,
                      long periodStart, int page) {
    }

    /** 納品の結果。leftovers は本人に返す品。 */
    public record Delivery(long companyId, String display, List<String> lines, BigDecimal paid, List<ItemStack> leftovers) {
    }

    private static final long QUOTA_PERIOD = 7 * Settings.DAY;

    private final Settings settings;
    private final CompanyStorage st;
    private final CompanyService companies;
    private final VaultService vault;
    private final String table;

    public BuybackService(Settings settings, CompanyStorage st, CompanyService companies, VaultService vault) {
        this.settings = settings;
        this.st = st;
        this.companies = companies;
        this.vault = vault;
        this.table = st.prefix + "buyback";
    }

    private List<Row> rows(Connection c, long companyId, boolean lock) throws SQLException {
        return st.list(c, "SELECT * FROM " + table + " WHERE company_id = ? ORDER BY id" + (lock ? " FOR UPDATE" : ""),
                rs -> new Row(rs.getLong("id"), rs.getLong("company_id"), rs.getBytes("item"), rs.getString("label"),
                        rs.getBigDecimal("price"), rs.getInt("quota"), rs.getInt("used"), rs.getLong("period_start"),
                        rs.getInt("page")), companyId);
    }

    public String add(UUID actor, String tag, ItemStack held, BigDecimal price, int quota, int page, long now)
            throws SQLException {
        if (ItemCodec.empty(held)) {
            throw new CompanyException("買い取る品を手に持ってから実行してください。");
        }
        byte[] item = ItemCodec.encodeOne(held);
        String label = ItemCodec.describe(held);
        ItemStack template = held.clone();
        template.setAmount(1);
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, tag, true);
            requireOfficer(x);
            List<Row> rows = rows(c, x.co().id(), true);
            int max = settings.buybackRows(x.co().level(), x.co().industry());
            if (rows.size() >= max) {
                throw new CompanyException("買取表は " + max + " 行までです（会社レベル・製造業で増えます）。");
            }
            for (Row r : rows) {
                if (ItemCodec.decodeOne(r.item()).isSimilar(template)) {
                    throw new CompanyException("その品はすでに買取表にあります（#" + r.id() + "）。");
                }
            }
            int pages = vault.pageCount(x.co());
            if (page < 1 || page > pages) {
                throw new CompanyException("納品先の倉庫ページは 1〜" + pages + " です。");
            }
            long id = st.insert(c, "INSERT INTO " + table + " (company_id, item, label, price, quota, used, period_start, page)"
                    + " VALUES (?, ?, ?, ?, ?, 0, ?, ?)", x.co().id(), item, label, price, quota, now, page);
            return "買取表に #" + id + " " + label + " を 1個 " + Money.format(price) + " で載せました"
                    + (quota > 0 ? "（週 " + quota + " 個まで）" : "") + "。納品先は倉庫 " + page + " ページです。";
        });
    }

    public String update(UUID actor, String tag, long id, String field, String value) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, tag, true);
            requireOfficer(x);
            Row r = null;
            for (Row row : rows(c, x.co().id(), true)) {
                if (row.id() == id) {
                    r = row;
                }
            }
            if (r == null) {
                throw new CompanyException("買取表に #" + id + " はありません。");
            }
            switch (field) {
                case "remove" -> {
                    st.exec(c, "DELETE FROM " + table + " WHERE id = ?", id);
                    return "#" + id + " " + r.label() + " を買取表から外しました。";
                }
                case "price" -> {
                    BigDecimal price = Money.parse(value);
                    st.exec(c, "UPDATE " + table + " SET price = ? WHERE id = ?", price, id);
                    return "#" + id + " の単価を " + Money.format(price) + " にしました。";
                }
                case "quota" -> {
                    int q = parseInt(value);
                    st.exec(c, "UPDATE " + table + " SET quota = ? WHERE id = ?", Math.max(0, q), id);
                    return "#" + id + " の週の上限を " + (q <= 0 ? "なし" : q + " 個") + " にしました。";
                }
                default -> throw new CompanyException("変えられるのは price / quota / remove です。");
            }
        });
    }

    public List<String> list(UUID uuid, String tag) throws SQLException {
        return st.db.read(c -> {
            Ctx x = companies.ctx(c, uuid, tag, false);
            List<String> out = new ArrayList<>();
            out.add(x.co().display() + " の買取表（" + settings.buybackRows(x.co().level(), x.co().industry()) + " 行まで）");
            for (Row r : rows(c, x.co().id(), false)) {
                int used = r.periodStart() + QUOTA_PERIOD <= System.currentTimeMillis() ? 0 : r.used();
                out.add("§e#" + r.id() + " §f" + r.label() + " §a" + Money.format(r.price()) + "/個"
                        + (r.quota() > 0 ? " §7今週 " + used + "/" + r.quota() : "") + " §8→ 倉庫 " + r.page() + "p");
            }
            if (out.size() == 1) {
                out.add("§7まだありません。社長・副社長が品を手に持って /company buyback add <単価> [週の上限] [倉庫ページ]");
            }
            out.add("§7納品: /company deliver（箱に入れて閉じると、買取表の品だけ買い取られます）");
            return out;
        });
    }

    /** 納品。items は本人の手元から取り出し済み。返らなかった品は leftovers で返す。 */
    public Delivery deliver(UUID uuid, String tag, ItemStack[] items, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, uuid, tag, true);
            Company co = x.co();
            if (!x.can(Perm.DELIVER)) {
                throw new CompanyException(x.rankName(x.me().rank()) + " には納品の権限がありません。");
            }
            if (co.status() != CompanyStatus.ACTIVE || co.suspended(now)) {
                throw new CompanyException(co.display() + " は休眠中か業務停止中で、買い取りできません。");
            }
            List<Row> rows = rows(c, co.id(), true);
            Map<Long, ItemStack> templates = new HashMap<>();
            for (Row r : rows) {
                templates.put(r.id(), ItemCodec.decodeOne(r.item()));
            }
            Map<Integer, ItemStack[]> pageItems = new HashMap<>();
            Map<Integer, Long> pageRev = new HashMap<>();
            Map<Long, Integer> usedNow = new HashMap<>();
            BigDecimal budget = co.free(settings.reserveRatio);
            BigDecimal spent = BigDecimal.ZERO;
            List<ItemStack> leftovers = new ArrayList<>();
            List<String> lines = new ArrayList<>();
            List<ItemCodec.Count> logged = new ArrayList<>();
            Map<Integer, List<ItemCodec.Count>> logByPage = new HashMap<>();

            for (ItemStack stack : items) {
                if (ItemCodec.empty(stack)) {
                    continue;
                }
                Row row = null;
                for (Row r : rows) {
                    if (templates.get(r.id()).isSimilar(stack)) {
                        row = r;
                    }
                }
                if (row == null) {
                    leftovers.add(stack);
                    continue;
                }
                int used = (row.periodStart() + QUOTA_PERIOD <= now ? 0 : row.used()) + usedNow.getOrDefault(row.id(), 0);
                int n = stack.getAmount();
                if (row.quota() > 0) {
                    n = Math.min(n, Math.max(0, row.quota() - used));
                }
                if (row.price().signum() > 0) {
                    BigDecimal room = budget.subtract(spent);
                    n = Math.min(n, room.divide(row.price(), 0, RoundingMode.DOWN).intValue());
                }
                if (n > 0 && !pageItems.containsKey(row.page())) {
                    if (vault.lockedByOther(c, co.id(), row.page(), uuid, now)) {
                        pageItems.put(row.page(), null);
                    } else {
                        VaultService.Page pg = vault.page(c, co.id(), row.page(), true);
                        pageItems.put(row.page(), ItemCodec.decode(pg.data(), 54));
                        pageRev.put(row.page(), pg.rev());
                    }
                }
                ItemStack[] target = pageItems.get(row.page());
                int accepted = 0;
                if (n > 0 && target != null) {
                    ItemStack put = stack.clone();
                    put.setAmount(n);
                    int left = ItemCodec.insert(target, put);
                    accepted = n - left;
                }
                if (accepted > 0) {
                    usedNow.merge(row.id(), accepted, Integer::sum);
                    BigDecimal pay = row.price().multiply(BigDecimal.valueOf(accepted));
                    spent = spent.add(pay);
                    lines.add("§f" + row.label() + " ×" + accepted + " §a+" + Money.format(pay));
                    ItemStack one = stack.clone();
                    one.setAmount(1);
                    logByPage.computeIfAbsent(row.page(), k -> new ArrayList<>()).add(new ItemCodec.Count(one, accepted));
                }
                if (accepted < stack.getAmount()) {
                    ItemStack rest = stack.clone();
                    rest.setAmount(stack.getAmount() - accepted);
                    leftovers.add(rest);
                    if (target == null && n > 0) {
                        lines.add("§c" + row.label() + ": 倉庫 " + row.page() + " ページを誰かが開いているので受け取れませんでした");
                    }
                }
            }
            for (Map.Entry<Integer, ItemStack[]> e : pageItems.entrySet()) {
                if (e.getValue() == null || !logByPage.containsKey(e.getKey())) {
                    continue;
                }
                int n = st.exec(c, "UPDATE " + vault.pagesTable() + " SET data = ?, rev = rev + 1 WHERE company_id = ? AND page = ? AND rev = ?",
                        ItemCodec.encode(e.getValue()), co.id(), e.getKey(), pageRev.get(e.getKey()));
                if (n != 1) {
                    throw new CompanyException("倉庫が他で書き換えられたので、もう一度納品してください。");
                }
                for (ItemCodec.Count d : logByPage.get(e.getKey())) {
                    vault.logPut(c, co.id(), e.getKey(), uuid, "DELIVER", d, now);
                    logged.add(d);
                }
            }
            for (Row r : rows) {
                Integer add = usedNow.get(r.id());
                if (add == null) {
                    continue;
                }
                if (r.periodStart() + QUOTA_PERIOD <= now) {
                    st.exec(c, "UPDATE " + table + " SET used = ?, period_start = ? WHERE id = ?", add, now, r.id());
                } else {
                    st.exec(c, "UPDATE " + table + " SET used = used + ? WHERE id = ?", add, r.id());
                }
            }
            if (spent.signum() > 0) {
                st.moveMoney(c, co, spent.negate(), now, uuid, LedgerKind.BUYBACK, "納品 " + logged.size() + " 品目（" + x.me().name() + "）");
            }
            if (!leftovers.isEmpty() && lines.isEmpty()) {
                lines.add("§7買取表に無い品・上限を超えた分・会社の残高を超えた分は返しました。");
            }
            return new Delivery(co.id(), co.display(), lines, spent, leftovers);
        });
    }

    private static void requireOfficer(Ctx x) {
        if (!x.officer()) {
            throw new CompanyException("買取表は社長・副社長だけが変えられます。");
        }
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new CompanyException("数字が読めません: " + s);
        }
    }
}
