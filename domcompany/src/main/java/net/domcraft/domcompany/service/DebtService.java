package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.Holder;
import net.domcraft.domcompany.model.LedgerKind;
import net.domcraft.domcompany.service.GovernanceService.Payout;
import net.domcraft.domcompany.storage.CompanyStorage;

/** DEFAULT の残債回収。DB 資産と Vault の間は loans の印をコミットしてから往復する。 */
public final class DebtService {
    public record Recovery(long loanId, UUID uuid, BigDecimal amount, long mark, int stage) { }
    private record Debt(long lender, Holder borrower, UUID guarantor, BigDecimal remaining, BigDecimal collateral,
                        Long mark, int stage, String status) { }
    private final CompanyStorage st;
    private final Settings s;
    private final GovernanceService gov;
    private final String loans;
    public DebtService(Settings s, CompanyStorage st, GovernanceService gov) {
        this.s = s; this.st = st; this.gov = gov; this.loans = st.prefix + "loans";
    }
    public List<UUID> linked(Connection c, UUID uuid) throws SQLException {
        return st.list(c, "SELECT other.uuid FROM " + st.players + " me JOIN " + st.players
                + " other ON other.ip_hash = me.ip_hash WHERE me.uuid = ? AND me.ip_hash IS NOT NULL AND other.uuid <> me.uuid ORDER BY other.uuid",
                rs -> UUID.fromString(rs.getString(1)), uuid);
    }
    public BigDecimal outstanding(Connection c, UUID uuid) throws SQLException {
        return st.one(c, "SELECT COALESCE(SUM(debt_remaining), 0) FROM " + loans
                + " WHERE status = 'DEFAULT' AND (borrower = ? OR guarantor = ?)", rs -> rs.getBigDecimal(1), Holder.player(uuid).key(), uuid);
    }
    public boolean blocked(Connection c, UUID uuid) throws SQLException {
        if (outstanding(c, uuid).signum() > 0) return true;
        Integer n = st.one(c, "SELECT COUNT(*) FROM " + loans + " l JOIN " + st.players
                + " other ON l.borrower = CONCAT('P:', other.uuid) JOIN " + st.players
                + " me ON me.ip_hash = other.ip_hash WHERE me.uuid = ? AND me.ip_hash IS NOT NULL AND other.uuid <> me.uuid"
                + " AND l.status = 'DEFAULT' AND l.debt_remaining > 0", rs -> rs.getInt(1), uuid);
        return n != null && n > 0;
    }
    private Debt debt(Connection c, long id) throws SQLException {
        return st.one(c, "SELECT * FROM " + loans + " WHERE id = ? FOR UPDATE", rs -> new Debt(rs.getLong("lender"),
                Holder.parse(rs.getString("borrower")), rs.getString("guarantor") == null ? null : UUID.fromString(rs.getString("guarantor")),
                rs.getBigDecimal("debt_remaining"), rs.getBigDecimal("collateral_held"), (Long) rs.getObject("collecting_at"),
                rs.getInt("recovery_stage"), rs.getString("status")), id);
    }
    public List<Payout> collect(Connection c, long loanId, long now) throws SQLException {
        Debt d = debt(c, loanId);
        if (d == null || !"DEFAULT".equals(d.status()) || d.mark() != null) return List.of();
        List<Payout> out = new ArrayList<>();
        if (d.collateral().signum() > 0) {
            BigDecimal take = d.collateral().min(d.remaining());
            recover(c, loanId, take, LedgerKind.LOAN_COLLATERAL, "担保", now);
            st.exec(c, "UPDATE " + loans + " SET collateral_held = collateral_held - ? WHERE id = ?", take, loanId);
        }
        if (debt(c, loanId).remaining().signum() <= 0) { release(c, loanId, now, out); return out; }
        if (d.borrower().isPlayer()) {
            wallet(c, loanId, d.borrower().player(), 1, now);
        } else {
            company(c, loanId, d.borrower().company(), now);
            guarantor(c, loanId, now, out);
        }
        return out;
    }
    private void wallet(Connection c, long id, UUID uuid, int stage, long now) throws SQLException {
        Debt d = debt(c, id);
        if (d.remaining().signum() <= 0) return;
        st.exec(c, "UPDATE " + loans + " SET recovery_stage = ?, collecting_uuid = ?, collecting_amount = ?,"
                + " collecting_at = ?, collecting_server = NULL WHERE id = ?", stage, uuid, d.remaining(), now * 1000 + stage, id);
    }
    /** 他の台にオンラインの人の所持金は、その台に任せる。未開始の印を1台だけが取得する。 */
    public List<Recovery> claim(long now) throws SQLException {
        List<Recovery> result = new ArrayList<>();
        for (long id : st.db.read(c -> st.list(c, "SELECT id FROM " + loans
                + " WHERE status = 'DEFAULT' AND recovery_stage > 0 AND collecting_at IS NOT NULL", rs -> rs.getLong(1)))) {
            Recovery r = st.db.tx(c -> {
                Debt d = debt(c, id);
                if (d == null || d.mark() == null || d.stage() == 0) return null;
                Object[] row = st.one(c, "SELECT collecting_uuid, collecting_server, collecting_amount FROM " + loans + " WHERE id = ?",
                        rs -> new Object[] {rs.getString(1), rs.getString(2), rs.getBigDecimal(3)}, id);
                UUID uuid = UUID.fromString((String) row[0]);
                if (row[1] != null) {
                    if (d.mark() / 1000 < now - 10 * 60 * 1000L) {
                        st.adminLog(c, null, d.lender(), uuid, "COLLECTION_UNKNOWN", "貸し倒れ #" + id + " 所持金回収の結果不明", now);
                        clear(c, id);
                        // 結果不明分は二重に引かず、DB資産から先へ進む。
                        List<Payout> payouts = new ArrayList<>();
                        afterWallet(c, id, uuid, d.stage(), now, payouts);
                        enqueue(c, payouts, now);
                    }
                    return null;
                }
                if (st.onlineElsewhere(c, uuid, s.serverName)) return null;
                st.exec(c, "UPDATE " + loans + " SET collecting_server = ?, collecting_at = ? WHERE id = ?",
                        s.serverName, now * 1000 + d.stage(), id);
                return new Recovery(id, uuid, (BigDecimal) row[2], now * 1000 + d.stage(), d.stage());
            });
            if (r != null) result.add(r);
        }
        return result;
    }
    /** actual は Vault で実際に引けた額（全額が無ければ所持金まで、失敗なら0）。 */
    public List<Payout> apply(Recovery r, BigDecimal actual, long now) throws SQLException {
        return st.db.tx(c -> {
            Debt d = debt(c, r.loanId());
            List<Payout> out = new ArrayList<>();
            boolean mine = d != null && d.mark() != null && d.mark() == r.mark() && d.stage() == r.stage();
            BigDecimal take = mine && "DEFAULT".equals(d.status()) ? actual.min(d.remaining()) : BigDecimal.ZERO;
            if (mine) {
                clear(c, r.loanId());
                var player = st.player(c, r.uuid(), false);
                String name = player == null || player.name() == null || player.name().isBlank()
                        ? r.uuid().toString().substring(0, 8) : player.name();
                recover(c, r.loanId(), take, LedgerKind.LOAN_RECOVERY, name + "の所持金", now);
                afterWallet(c, r.loanId(), r.uuid(), r.stage(), now, out);
            }
            if (actual.compareTo(take) > 0) out.add(new Payout(d == null ? 0 : d.lender(), r.uuid(), actual.subtract(take), false, "貸し倒れ回収の返金 #" + r.loanId()));
            // DB の再試行後にも失わないよう、支払いは同じトランザクションで待ち行列へ。
            enqueue(c, out, now);
            return List.of();
        });
    }
    private void clear(Connection c, long id) throws SQLException {
        st.exec(c, "UPDATE " + loans + " SET collecting_at = NULL, collecting_amount = NULL, collecting_uuid = NULL, collecting_server = NULL, recovery_stage = 0 WHERE id = ?", id);
    }
    private void afterWallet(Connection c, long id, UUID uuid, int stage, long now, List<Payout> out) throws SQLException {
        assets(c, id, uuid, now);
        if (stage == 1) guarantor(c, id, now, out);
        else release(c, id, now, out);
    }
    private void guarantor(Connection c, long id, long now, List<Payout> out) throws SQLException {
        Debt d = debt(c, id);
        if (d.remaining().signum() > 0 && d.guarantor() != null) wallet(c, id, d.guarantor(), 2, now);
        else release(c, id, now, out);
    }
    private void assets(Connection c, long id, UUID uuid, long now) throws SQLException {
        Debt d = debt(c, id);
        // 預金は他の銀行にある分。銀行の現金以上は動かさない。
        for (Object[] row : st.list(c, "SELECT company_id, principal FROM " + st.prefix
                + "deposits WHERE uuid = ? AND company_id <> ? ORDER BY company_id FOR UPDATE",
                rs -> new Object[] {rs.getLong(1), rs.getBigDecimal(2)}, uuid, d.lender())) {
            Company bank = st.company(c, (Long) row[0], true);
            BigDecimal take = ((BigDecimal) row[1]).min(bank.balance()).min(debt(c, id).remaining());
            if (take.signum() <= 0) continue;
            st.moveMoney(c, bank, take.negate(), now, uuid, LedgerKind.LOAN_RECOVERY, "預金から貸し倒れ回収 #" + id);
            st.exec(c, "UPDATE " + st.prefix + "deposits SET principal = principal - ? WHERE company_id = ? AND uuid = ?", take, bank.id(), uuid);
            st.exec(c, "UPDATE " + st.companies + " SET deposits_total = GREATEST(deposits_total - ?, 0) WHERE id = ?", take, bank.id());
            recover(c, id, take, LedgerKind.LOAN_RECOVERY, "預金", now);
        }
        for (Object[] row : st.list(c, "SELECT id, amount FROM " + st.prefix + "payouts WHERE uuid = ? AND delivered_at IS NULL ORDER BY id FOR UPDATE",
                rs -> new Object[] {rs.getLong(1), rs.getBigDecimal(2)}, uuid)) {
            BigDecimal take = ((BigDecimal) row[1]).min(debt(c, id).remaining());
            if (take.signum() <= 0) break;
            // claim() が古い金額を読んでいても CAS に負けるよう元の行を完了にする。
            // 一部だけなら余りを別の Payout として戻す。
            st.exec(c, "UPDATE " + st.prefix + "payouts SET delivered_at = ? WHERE id = ? AND delivered_at IS NULL", now, row[0]);
            BigDecimal rest = ((BigDecimal) row[1]).subtract(take);
            if (rest.signum() > 0) st.exec(c, "INSERT INTO " + st.prefix
                    + "payouts (uuid, amount, memo, company_id, refund, created_at) SELECT uuid, ?, memo, company_id, refund, ? FROM "
                    + st.prefix + "payouts WHERE id = ?", rest, now, row[0]);
            recover(c, id, take, LedgerKind.LOAN_RECOVERY, "受け取り待ち", now);
        }
        for (long co : st.list(c, "SELECT company_id FROM " + st.members + " WHERE uuid = ? AND role = 'PRESIDENT' ORDER BY company_id",
                rs -> rs.getLong(1), uuid)) company(c, id, co, now);
    }
    private void company(Connection c, long id, long companyId, long now) throws SQLException {
        Debt d = debt(c, id);
        if (companyId == d.lender()) return; // 銀行自身の口座を循環させて借金を消さない
        Company co = st.company(c, companyId, true);
        if (co == null || co.dissolved()) return;
        BigDecimal take = co.free(s.reserveRatio).min(d.remaining());
        if (take.signum() <= 0) return;
        st.moveMoney(c, co, take.negate(), now, null, LedgerKind.LOAN_RECOVERY, "貸し倒れ回収 #" + id);
        st.noticeOfficers(c, co.id(), "貸付 #" + id + " の残債回収として会社口座から " + Money.format(take) + " を引きました。", now);
        recover(c, id, take, LedgerKind.LOAN_RECOVERY, co.display(), now);
    }
    private void recover(Connection c, long id, BigDecimal amount, LedgerKind kind, String source, long now) throws SQLException {
        if (amount.signum() <= 0) return;
        Debt d = debt(c, id);
        gov.credit(c, d.lender(), amount, now, null, kind, "貸付 #" + id + " " + source);
        st.exec(c, "UPDATE " + loans + " SET debt_remaining = GREATEST(debt_remaining - ?, 0), remaining = GREATEST(remaining - ?, 0) WHERE id = ?", amount, amount, id);
        String msg = "貸付 #" + id + ": " + source + "から " + Money.format(amount) + " を回収。残債 " + Money.format(d.remaining().subtract(amount)) + "。";
        st.noticeOfficers(c, d.lender(), msg, now);
        if (d.borrower().isPlayer()) st.notice(c, d.borrower().player(), d.lender(), msg, now);
        else st.noticeOfficers(c, d.borrower().company(), msg, now);
        if (d.guarantor() != null) st.notice(c, d.guarantor(), d.lender(), msg, now);
        st.adminLog(c, null, d.lender(), d.borrower().isPlayer() ? d.borrower().player() : null, "LOAN_RECOVERY", msg, now);
    }
    private void release(Connection c, long id, long now, List<Payout> out) throws SQLException {
        Debt d = debt(c, id);
        if (d.remaining().signum() > 0 || d.collateral().signum() <= 0) return;
        if (d.borrower().isPlayer()) out.add(new Payout(d.lender(), d.borrower().player(), d.collateral(), false, "担保の返却 #" + id));
        else gov.credit(c, d.borrower().company(), d.collateral(), now, null, LedgerKind.REFUND, "担保の返却 #" + id);
        st.exec(c, "UPDATE " + loans + " SET collateral_held = 0 WHERE id = ?", id);
    }
    private void enqueue(Connection c, List<Payout> out, long now) throws SQLException {
        for (Payout p : out) st.exec(c, "INSERT INTO " + st.prefix + "payouts (uuid, amount, memo, company_id, refund, created_at) VALUES (?, ?, ?, ?, 0, ?)", p.to(), p.amount(), p.memo(), p.companyId(), now);
    }
    public List<Payout> collectAll(UUID joining, long now) throws SQLException {
        List<Payout> out = new ArrayList<>();
        for (long id : st.db.read(c -> st.list(c, "SELECT id FROM " + loans + " WHERE status = 'DEFAULT' AND debt_remaining > 0"
                + (joining == null ? "" : " AND (borrower = ? OR guarantor = ?)"), rs -> rs.getLong(1),
                joining == null ? new Object[0] : new Object[] {Holder.player(joining).key(), joining}))) {
            out.addAll(st.db.tx(c -> collect(c, id, now)));
        }
        return out;
    }
}
