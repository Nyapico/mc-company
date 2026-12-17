package net.domcraft.domcompany.service;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.model.Rank;
import net.domcraft.domcompany.service.CompanyService.Ctx;
import net.domcraft.domcompany.storage.CompanyStorage;
import net.domcraft.domcompany.storage.ItemCodec;

/**
 * 会社倉庫（54枠 × ページ）の DB 側。
 *
 * <p>同じページを2人で開かせない。開くときに vault_locks の行を取り、開いている間は延長し続け、
 * 閉じたら外す。台が落ちても lock-seconds で外れる。保存は rev の一致を条件に書く（楽観ロック）ので、
 * 万一ロックが切れて別の人が書いていたら、上書きせずに失敗する。
 */
public final class VaultService {

    /** ページの設定。roles は「この階級以上ならできる」。 */
    public record Page(long companyId, int page, String name, Rank viewRole, Rank putRole, Rank takeRole, byte[] data, long rev) {
    }

    /** 開けたときの中身と、この人ができること。 */
    public record Opened(long companyId, String display, int page, int pages, String pageName, byte[] data, long rev,
                         boolean canPut, boolean canTake, String token, boolean claim) {
    }

    /** 保存に失敗した（ロックが切れて他の人が書いた）。 */
    public static final class StaleException extends RuntimeException {
        public StaleException(String message) {
            super(message, null, false, false);
        }
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final CompanyService companies;
    private final String pages;
    private final String locks;
    private final String log;

    public VaultService(Settings settings, CompanyStorage st, CompanyService companies) {
        this.settings = settings;
        this.st = st;
        this.companies = companies;
        this.pages = st.prefix + "vault_pages";
        this.locks = st.prefix + "vault_locks";
        this.log = st.prefix + "vault_log";
    }

    public int pageCount(Company co) {
        return settings.vaultPages(co.level(), co.industry());
    }

    public Page page(Connection c, long companyId, int page, boolean lock) throws SQLException {
        st.exec(c, "INSERT IGNORE INTO " + pages + " (company_id, page) VALUES (?, ?)", companyId, page);
        return st.one(c, "SELECT * FROM " + pages + " WHERE company_id = ? AND page = ?" + (lock ? " FOR UPDATE" : ""),
                rs -> new Page(rs.getLong("company_id"), rs.getInt("page"), rs.getString("name"),
                        Rank.valueOf(rs.getString("view_role")), Rank.valueOf(rs.getString("put_role")),
                        Rank.valueOf(rs.getString("take_role")), rs.getBytes("data"), rs.getLong("rev")),
                companyId, page);
    }

    /** 階級 r の人が、最低階級 need の操作をできるか。役員（と社長代行）は常にできる。 */
    static boolean allowed(Ctx x, Rank need) {
        return x.officer() || x.me().rank().ordinal() <= need.ordinal();
    }

    /** ページを開く（ロックを取る）。 */
    public Opened open(UUID uuid, String tag, int page, String server, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, uuid, tag, false);
            Company co = x.co();
            int count = pageCount(co);
            if (page < 1 || page > count) {
                throw new CompanyException("倉庫は " + count + " ページまでです（会社レベルで増えます）。");
            }
            Page pg = page(c, co.id(), page, true);
            if (!allowed(x, pg.viewRole())) {
                throw new CompanyException("倉庫の " + page + " ページは " + x.rankName(pg.viewRole()) + " 以上しか開けません。");
            }
            String token = takeLock(c, co.id(), page, uuid, server, now);
            boolean suspended = co.suspended(now);
            boolean canTake = allowed(x, pg.takeRole()) && !suspended;
            boolean canPut = allowed(x, pg.putRole());
            return new Opened(co.id(), co.display(), page, count, pg.name(), pg.data(), pg.rev(), canPut, canTake, token, false);
        });
    }

    /**
     * ロックを取り、この画面だけの合言葉（token）を返す。有効なロックがあれば、本人のものでも断る。
     *
     * <p>本人なら開き直してよい、としていた頃は、同じページを2枚開くと1枚目を閉じたときの解放で
     * 2枚目のロックまで消え、2枚目の保存が全部失敗して取った品が手元にも倉庫にも残った。
     * 保存・延長・解放は token で照合するので、古い画面が新しいロックに触ることもない。
     */
    public String takeLock(Connection c, long companyId, int page, UUID uuid, String server, long now) throws SQLException {
        st.exec(c, "INSERT IGNORE INTO " + locks + " (company_id, page, holder, server, expires_at) VALUES (?, ?, ?, ?, 0)",
                companyId, page, uuid, server);
        Object[] row = st.one(c, "SELECT holder, expires_at FROM " + locks + " WHERE company_id = ? AND page = ? FOR UPDATE",
                rs -> new Object[] {rs.getString(1), rs.getLong(2)}, companyId, page);
        String holder = (String) row[0];
        long expires = (Long) row[1];
        if (expires > now) {
            if (holder.equals(uuid.toString())) {
                throw new CompanyException("倉庫の " + page + " ページはもう開いています（閉じてから開き直してください。"
                        + "台が落ちた直後なら " + (settings.vaultLockMillis / 1000) + " 秒ほどで開けるようになります）。");
            }
            CompanyStorage.PlayerRow p = st.player(c, UUID.fromString(holder), false);
            throw new CompanyException("倉庫の " + page + " ページは " + (p == null ? "誰か" : p.name()) + " が使用中です。");
        }
        String token = UUID.randomUUID().toString();
        st.exec(c, "UPDATE " + locks + " SET holder = ?, token = ?, server = ?, expires_at = ? WHERE company_id = ? AND page = ?",
                uuid, token, server, now + settings.vaultLockMillis, companyId, page);
        return token;
    }

    /** そのページが開かれているか（納品で使う）。本人が開いていても書かない（開いている画面の保存とぶつかるため）。 */
    public boolean lockedByOther(Connection c, long companyId, int page, UUID uuid, long now) throws SQLException {
        Long expires = st.one(c, "SELECT expires_at FROM " + locks + " WHERE company_id = ? AND page = ?",
                rs -> rs.getLong(1), companyId, page);
        return expires != null && expires > now;
    }

    /**
     * ロックを延ばす。false なら画面を閉じる（ロックを失った、除名された、見る・入れる・出す権限のどれかが
     * 開いたときより狭くなった、業種の変更でページが無くなった）。
     * 開いている間に除名・降格された人が、閉じるまで出し入れし続けられないようにするため。
     */
    public boolean heartbeat(long companyId, int page, UUID uuid, String token, boolean claim, boolean canPut, boolean canTake,
                             long now) throws SQLException {
        return st.db.tx(c -> {
            int n = st.exec(c, "UPDATE " + locks + " SET expires_at = ? WHERE company_id = ? AND page = ? AND holder = ? AND token = ?",
                    now + settings.vaultLockMillis, companyId, page, uuid, token);
            if (n != 1) {
                return false;
            }
            if (claim) {
                return true;
            }
            Member m = st.member(c, companyId, uuid);
            if (m == null) {
                return false;
            }
            Company co = st.company(c, companyId, false);
            if (co == null || co.dissolved() || page > pageCount(co)) {
                return false;
            }
            Page pg = page(c, companyId, page, false);
            Ctx x = companies.ctx(c, uuid, co.tag(), false);
            if (!allowed(x, pg.viewRole()) || (canPut && !allowed(x, pg.putRole()))) {
                return false;
            }
            return !canTake || (!co.suspended(now) && allowed(x, pg.takeRole()));
        });
    }

    /** いま DB にある中身（保存の結果が分からないときの照合用）。 */
    public Page current(long companyId, int page) throws SQLException {
        return st.db.read(c -> st.one(c, "SELECT * FROM " + pages + " WHERE company_id = ? AND page = ?",
                rs -> new Page(rs.getLong("company_id"), rs.getInt("page"), rs.getString("name"),
                        Rank.valueOf(rs.getString("view_role")), Rank.valueOf(rs.getString("put_role")),
                        Rank.valueOf(rs.getString("take_role")), rs.getBytes("data"), rs.getLong("rev")),
                companyId, page));
    }

    /**
     * 中身を保存する。ロックが自分のもので、rev が一致するときだけ書く。返り値は新しい rev。
     * diff は出し入れの記録（正 = 入れた、負 = 出した）。
     */
    public long save(long companyId, int page, UUID uuid, String token, byte[] data, long rev, List<ItemCodec.Count> diff,
                     boolean release, long now) throws SQLException {
        return st.db.tx(c -> {
            String[] row = st.one(c, "SELECT holder, token FROM " + locks + " WHERE company_id = ? AND page = ? FOR UPDATE",
                    rs -> new String[] {rs.getString(1), rs.getString(2)}, companyId, page);
            if (row == null || !uuid.toString().equals(row[0]) || !token.equals(row[1])) {
                throw new StaleException("倉庫のロックが切れていました");
            }
            Company co = st.company(c, companyId, false);
            if (co != null && !co.dissolved() && page > pageCount(co)) {
                // 開いている間に業種の倉庫の段が下がり、このページが無くなった
                throw new StaleException("倉庫のページが無くなっていました");
            }
            int n = st.exec(c, "UPDATE " + pages + " SET data = ?, rev = rev + 1 WHERE company_id = ? AND page = ? AND rev = ?",
                    data, companyId, page, rev);
            if (n != 1) {
                throw new StaleException("倉庫が他で書き換えられていました");
            }
            for (ItemCodec.Count d : diff) {
                st.exec(c, "INSERT INTO " + log + " (company_id, page, at, uuid, action, item, amount) VALUES (?, ?, ?, ?, ?, ?, ?)",
                        companyId, page, now, uuid, d.amount() > 0 ? "PUT" : "TAKE", ItemCodec.describe(d.template()),
                        Math.abs(d.amount()));
            }
            if (release) {
                st.exec(c, "DELETE FROM " + locks + " WHERE company_id = ? AND page = ? AND token = ?", companyId, page, token);
            }
            return rev + 1;
        });
    }

    public void release(long companyId, int page, String token) throws SQLException {
        st.db.tx(c -> st.exec(c, "DELETE FROM " + locks + " WHERE company_id = ? AND page = ? AND token = ?", companyId, page, token));
    }

    /** 保存に失敗したことを運営の記録に残す（Discord 通知の対象 VAULT_SAVE_FAILED）。 */
    public void reportFailure(long companyId, UUID uuid, String message, long now) throws SQLException {
        st.db.tx(c -> {
            st.adminLog(c, null, companyId, uuid, "VAULT_SAVE_FAILED", message, now);
            return null;
        });
    }

    /** ページの名前・権限を変える（社長・副社長）。 */
    public String configure(UUID actor, String tag, int page, String field, String value) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, tag, true);
            if (!x.officer()) {
                throw new CompanyException("倉庫の設定は社長・副社長だけが変えられます。");
            }
            int count = pageCount(x.co());
            if (page < 1 || page > count) {
                throw new CompanyException("倉庫は " + count + " ページまでです。");
            }
            page(c, x.co().id(), page, true);
            String f = field.toLowerCase(Locale.ROOT);
            if (f.equals("name") || f.equals("名前")) {
                String name = CompanyStorage.trim(value.replace("§", "").trim(), 32);
                st.exec(c, "UPDATE " + pages + " SET name = ? WHERE company_id = ? AND page = ?", name, x.co().id(), page);
                return page + " ページの名前を「" + name + "」にしました。";
            }
            Rank r = Rank.parse(value);
            if (r == null) {
                throw new CompanyException("階級は 社長 / 副社長 / 幹部 / 平社員 / 見習い のどれかです。");
            }
            String col = switch (f) {
                case "view", "閲覧" -> "view_role";
                case "put", "入れる" -> "put_role";
                case "take", "出す" -> "take_role";
                default -> throw new CompanyException("変えられるのは name / view / put / take です。");
            };
            st.exec(c, "UPDATE " + pages + " SET " + col + " = ? WHERE company_id = ? AND page = ?", r, x.co().id(), page);
            return page + " ページの「" + f + "」を " + x.rankName(r) + " 以上にしました。";
        });
    }

    public List<String> logLines(UUID uuid, String tag, int pageNo) throws SQLException {
        return st.db.read(c -> {
            Ctx x = companies.ctx(c, uuid, tag, false);
            if (!x.can(net.domcraft.domcompany.model.Perm.VIEW_LOG)) {
                throw new CompanyException("記録を見る権限がありません。");
            }
            List<String> out = new java.util.ArrayList<>();
            out.add(x.co().display() + " の倉庫の出し入れ（" + pageNo + " ページ目）");
            out.addAll(st.list(c, "SELECT l.*, p.name FROM " + log + " l LEFT JOIN " + st.players + " p ON p.uuid = l.uuid"
                            + " WHERE l.company_id = ? ORDER BY l.id DESC LIMIT 10 OFFSET ?",
                    rs -> "§7" + net.domcraft.domcompany.command.Views.time(rs.getLong("at"), settings.zone) + " §f"
                            + (rs.getString("name") == null ? "?" : rs.getString("name")) + " "
                            + (switch (rs.getString("action")) {
                                case "PUT" -> "§a入れた";
                                case "TAKE" -> "§c出した";
                                default -> "§e" + rs.getString("action");
                            }) + " §f" + rs.getString("item") + " ×" + rs.getInt("amount") + " §8(p" + rs.getInt("page") + ")",
                    x.co().id(), (pageNo - 1) * 10));
            return out;
        });
    }

    /** 納品などで倉庫に入れたことを記録する。 */
    public void logPut(Connection c, long companyId, int page, UUID uuid, String action, ItemCodec.Count d, long now)
            throws SQLException {
        st.exec(c, "INSERT INTO " + log + " (company_id, page, at, uuid, action, item, amount) VALUES (?, ?, ?, ?, ?, ?, ?)",
                companyId, page, now, uuid, action, ItemCodec.describe(d.template()), Math.abs(d.amount()));
    }

    /** 解散した会社の倉庫を、元社長が引き取れるようにする（清算のときに呼ぶ）。 */
    public void addClaim(Connection c, Company co, long now) throws SQLException {
        if (countNonEmptyPages(c, co.id()) == 0) {
            return;
        }
        UUID president = null;
        for (Member m : st.members(c, co.id())) {
            if (m.rank() == Rank.PRESIDENT) {
                president = m.uuid();
            }
        }
        if (president == null) {
            return;
        }
        st.exec(c, "INSERT IGNORE INTO " + st.prefix + "vault_claims (company_id, uuid, at) VALUES (?, ?, ?)", co.id(), president, now);
        st.notice(c, president, co.id(), co.display() + " の倉庫に物が残っています。/company vault claim で引き取れます。", now);
    }

    /** 引き取れる解散済みの会社。 */
    public List<Company> claims(UUID uuid) throws SQLException {
        return st.db.read(c -> st.list(c, "SELECT co.* FROM " + st.prefix + "vault_claims v JOIN " + st.companies
                + " co ON co.id = v.company_id WHERE v.uuid = ?", st::company, uuid));
    }

    /** 解散済みの会社の倉庫を開く（出すだけ）。 */
    public Opened openClaim(UUID uuid, long companyId, int page, String server, long now) throws SQLException {
        return st.db.tx(c -> {
            String who = st.one(c, "SELECT uuid FROM " + st.prefix + "vault_claims WHERE company_id = ?", rs -> rs.getString(1), companyId);
            if (who == null || !who.equals(uuid.toString())) {
                throw new CompanyException("引き取れる倉庫ではありません。");
            }
            Company co = st.company(c, companyId, false);
            Integer max = st.one(c, "SELECT MAX(page) FROM " + pages + " WHERE company_id = ?", rs -> rs.getInt(1), companyId);
            int count = max == null ? 1 : Math.max(1, max);
            if (page < 1 || page > count) {
                throw new CompanyException("ページは 1〜" + count + " です。");
            }
            Page pg = page(c, companyId, page, true);
            String token = takeLock(c, companyId, page, uuid, server, now);
            return new Opened(companyId, co.display(), page, count, "引き取り", pg.data(), pg.rev(), false, true, token, true);
        });
    }

    String pagesTable() {
        return pages;
    }

    /** 解散した会社の倉庫に残っていた物を、社長のメールボックスなどへ移す仕組みは無い。清算時に記録だけ残す。 */
    public int countNonEmptyPages(Connection c, long companyId) throws SQLException {
        Integer n = st.one(c, "SELECT COUNT(*) FROM " + pages + " WHERE company_id = ? AND data IS NOT NULL",
                rs -> rs.getInt(1), companyId);
        return n == null ? 0 : n;
    }

    Member member(Connection c, long companyId, UUID uuid) throws SQLException {
        return st.member(c, companyId, uuid);
    }
}
