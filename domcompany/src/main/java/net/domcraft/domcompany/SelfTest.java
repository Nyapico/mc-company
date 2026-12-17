package net.domcraft.domcompany;

import java.math.BigDecimal;
import net.domcraft.domcompany.loan.RepayMode;
import net.domcraft.domcompany.loan.ContractBook;
import net.domcraft.domcompany.integration.MailboxBridge;
import net.domcraft.domcompany.service.FinanceService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.CompanyStatus;
import net.domcraft.domcompany.model.CompanyType;
import net.domcraft.domcompany.model.Industry;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.model.PendingAction;
import net.domcraft.domcompany.model.Rank;
import net.domcraft.domcompany.service.BankService;
import net.domcraft.domcompany.service.BuybackService;
import net.domcraft.domcompany.service.MarketService;
import net.domcraft.domcompany.service.CompanyService;
import net.domcraft.domcompany.service.GovernanceService;
import net.domcraft.domcompany.service.GovernanceService.Payout;
import net.domcraft.domcompany.storage.CompanyStorage;
import net.domcraft.domcompany.storage.Database;
import java.sql.Connection;
import net.domcraft.domcompany.model.Holder;
import net.domcraft.domcompany.storage.ItemCodec;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

/**
 * /companyadmin selftest。本物と同じ DB に「domcompany_selftest_」の表を作って試し、最後に消す。
 * Vault は使わない（会社口座と DB の層だけ）。3台の同時実行はスレッドの同時実行で代える。
 */
public final class SelfTest {

    private final DomCompanyPlugin plugin;
    private final List<String> out = new ArrayList<>();
    private Settings s;
    private CompanyStorage st;
    private GovernanceService gov;
    private CompanyService companies;
    private BankService bank;
    private Services sv;
    private int seq;

    public SelfTest(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    private static final java.util.concurrent.atomic.AtomicBoolean RUNNING = new java.util.concurrent.atomic.AtomicBoolean();

    public List<String> run() {
        // 同じ試験用の表を使うので、2つ同時に走ると片方の後片付けがもう片方の表を消す
        if (!RUNNING.compareAndSet(false, true)) {
            return List.of("§c自己試験はいま走っています。終わってからもう一度。");
        }
        try {
            return runOnce();
        } finally {
            RUNNING.set(false);
        }
    }

    private List<String> runOnce() {
        out.add("DomCompany 自己試験");
        YamlConfiguration cfg = new YamlConfiguration();
        for (Map.Entry<String, Object> e : plugin.getConfig().getValues(true).entrySet()) {
            if (!(e.getValue() instanceof org.bukkit.configuration.ConfigurationSection)) {
                cfg.set(e.getKey(), e.getValue());
            }
        }
        // 大口出金の判定は試験4で別に確かめるので、ここでは外す
        cfg.set("large-withdraw-ratio", 1.0);
        cfg.set("reserve-ratio", 0.5);
        cfg.set("finance.loan-rate-max", 5);
        cfg.set("finance.interest-only-rate-max-per-day", 5);
        cfg.set("finance.loan-interval-days-min", 1);
        cfg.set("finance.loan-interval-days-max", 30);
        cfg.set("finance.request-max-open", 3);
        cfg.set("payroll.default-min-play-minutes", 60);
        s = new Settings(cfg);
        Database db = new Database(cfg.getConfigurationSection("database"), plugin.getLogger());
        st = new CompanyStorage(db, "domcompany_selftest_");
        try {
            st.dropAll();
            st.init();
            sv = new Services(s, st, plugin.getLogger());
            sv.finance.setMailbox(new MailboxBridge() {
                @Override public boolean available() { return true; }
                @Override public void send(UUID to, String name, String bank, long id, ItemStack book, int days) { contractRecipients.add(to); }
            });
            gov = sv.governance;
            companies = sv.companies;
            bank = sv.bank;
            test("1 同時出金で残高が負にならない", this::concurrentWithdraw);
            test("2 預金の保全分は引き出せない", this::reserve);
            test("3 所属は3社まで（同時加入）", this::membershipCap);
            test("4 重大操作は期限後に1回だけ・取消は実行されない", this::pending);
            test("5 失踪: 代行が立ち、さらに社長が交代する", this::absence);
            test("6 維持費: 3回で休眠・払えば復帰・6回で清算", this::fee);
            test("7 1日の出金上限と日付の切り替わり", this::dailyLimit);
            test("8 清算が同時に走っても1回だけ", this::liquidationOnce);
            test("9 給与: 下の階級から払う・プレイ時間の下限・未払いの連続", this::payroll);
            test("10 買い取り: 上限・倉庫へ入る・開いているページには入れない", this::buyback);
            if (s.stockEnabled) {
                test("11 株: 相対取引（承認）・配当・解散時の按分", this::shares);
                test("12 株主総会: 特別決議で解散・投票不足は不成立", this::meeting);
                test("13 取引所: 同時の買い注文でも株とお金が合う", this::marketConcurrency);
                test("14 TOB: 応募超過の按分", this::tob);
                test("18 親子会社: 子会社の設立・数の上限・親の株を持てない・持ち合い", this::group);
            } else {
                out.add("§7株は無効のため省略");
            }
            test("15 預金: 保全・利息・取り付け・清算は預金者が先", this::finance);
            test("16 貸付: 自動返済・延滞で貸し倒れ・会社の借り手", this::loans);
            test("19 倉庫のロック: 2人目は開けない・期限で外れる・古い保存は失敗", this::vaultLock);
            test("21 受け取り待ち: 同時に取り出しても1回だけ・戻せば再び取れる", this::inbox);
            test("22 別の台にいる人からは返済を引かない", this::onlineElsewhere);
            test("23 掃除: 古い通知・倉庫の記録は消え、台帳は残る", this::cleanup);
            test("24 運営への通知: 同時に取り出しても1件を1台だけが送る", this::alerts);
            test("25 サブ垢の見張り: 同じ IP の社員（株が有効なら売買も）が出る", this::altsCheck);
            test("26 業種: 費用の計算・差額の支払い・銀行は法人だけ・ショップ枠・倉庫を下げる条件", this::industry);
            test("27 土地: 前払い・町へ9割・上限・滞納で引き上げ期間・予告は日割り・解約・町の消滅・1区画1件", this::land);
            test("28 貸付の計算: 元利均等・利息切上げ・方式別上限・間隔・回数", this::loanMath);
            test("29 貸付の同意: 保証人待ち・担保・銀行不足・失効返却・控え", this::loanConsent);
            test("30 利息のみ: 間隔・元本維持・未払加算・全額返済", this::interestOnlyLoan);
            test("31 貸し倒れ回収: 担保→所持金→預金→支払い→会社→保証人→残り・別の台", this::loanRecovery);
            test("32 借金の制限: 本人・保証人・同じ回線・設立・入社・依頼・申し出", this::loanBlocked);
            test("33 借入依頼: 上限・失効・ANSWERED・取消・拒否", this::loanRequests);
            test("34 契約書: 本・ページ・PDC", this::contractBook);
        } catch (Exception e) {
            out.add("§c試験の準備に失敗: " + e);
        } finally {
            try {
                st.dropAll();
            } catch (Exception e) {
                out.add("§c試験用の表を消せませんでした: " + e);
            }
            db.close();
        }
        long fails = out.stream().filter(l -> l.startsWith("§cFAIL")).count();
        out.add(fails == 0 ? "§a全項目 PASS" : "§c" + fails + " 項目 FAIL");
        // RCON から呼ぶと返事が先に返ってしまうので、結果はログにも残す
        for (String line : out) {
            plugin.getLogger().info("[selftest] " + line.replaceAll("§.", ""));
        }
        return out;
    }

    @FunctionalInterface
    private interface Check {
        void run() throws Exception;
    }

    private void test(String name, Check check) {
        try {
            check.run();
            out.add("§aPASS §f" + name);
        } catch (Throwable t) {
            out.add("§cFAIL §f" + name + " §7" + t.getMessage());
            plugin.getLogger().warning("自己試験 FAIL " + name + ": " + t);
        }
    }

    private static void ok(boolean cond, String what) {
        if (!cond) {
            throw new AssertionError(what);
        }
    }

    // ------------------------------------------------------------------ 道具

    private UUID player(long now) throws Exception {
        UUID u = UUID.randomUUID();
        String name = "st" + (++seq) + "_" + u.toString().substring(0, 6);
        st.db.tx(c -> {
            st.upsertPlayer(c, u, name, now);
            return null;
        });
        return u;
    }

    private String name(UUID u) throws Exception {
        return st.db.read(c -> st.player(c, u, false).name());
    }

    private Company found(UUID president, CompanyType type, String tag, long now) throws Exception {
        return found(president, type, s.preset("小売業"), tag, now);
    }

    private Company found(UUID president, CompanyType type, Industry industry, String tag, long now) throws Exception {
        return companies.create(president, name(president), type, industry, tag, "試験会社" + tag, now);
    }

    private long hold(long companyId, Holder h) throws Exception {
        return st.db.read(c -> sv.stocks.holding(c, companyId, h));
    }

    private BigDecimal sumPayouts(List<Payout> ps, UUID to) {
        BigDecimal t = BigDecimal.ZERO;
        for (Payout p : ps) {
            if (p.to().equals(to)) {
                t = t.add(p.amount());
            }
        }
        return t;
    }

    private static boolean eq(BigDecimal a, String b) {
        return a.compareTo(new BigDecimal(b)) == 0;
    }

    private <T> boolean fails(Check c) {
        try {
            c.run();
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    private void join(Company co, UUID president, UUID u, long now) throws Exception {
        companies.invite(president, co.tag(), name(u), now);
        companies.accept(u, name(u), co.tag(), now);
    }

    private Company company(long id) throws Exception {
        return st.db.read(c -> st.company(c, id, false));
    }

    private void sql(String q, Object... args) throws Exception {
        st.db.tx(c -> st.exec(c, q, args));
    }

    private <T> List<T> parallel(int n, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<T>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            fs.add(pool.submit(() -> {
                gate.await();
                return task.call();
            }));
        }
        gate.countDown();
        List<T> results = new ArrayList<>();
        for (Future<T> f : fs) {
            try {
                results.add(f.get(60, TimeUnit.SECONDS));
            } catch (java.util.concurrent.ExecutionException e) {
                results.add(null);
                note(e.getCause());
            }
        }
        pool.shutdownNow();
        return results;
    }

    /** 並列で失敗した理由を記録する（業務上の失敗は数えるだけ、DB の失敗は内容を出す）。 */
    private void note(Throwable t) {
        if (t instanceof net.domcraft.domcompany.service.CompanyException) {
            return;
        }
        plugin.getLogger().warning("自己試験の並列処理で失敗: " + t);
    }

    private int countLedger(long companyId, String kind) throws Exception {
        Integer n = st.db.read(c -> st.one(c, "SELECT COUNT(*) FROM " + st.ledger + " WHERE company_id = ? AND kind = ?",
                rs -> rs.getInt(1), companyId, kind));
        return n == null ? 0 : n;
    }

    // ------------------------------------------------------------------ 試験

    private void concurrentWithdraw() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        Company co = found(a, CompanyType.CORPORATION, "TWA", now);
        BigDecimal start = company(co.id()).balance();
        BigDecimal each = new BigDecimal("20000");
        List<Boolean> r = parallel(20, () -> {
            bank.debit(a, "TWA", each, "同時出金", now);
            return true;
        });
        long success = r.stream().filter(Boolean.TRUE::equals).count();
        BigDecimal end = company(co.id()).balance();
        ok(end.signum() >= 0, "残高が負: " + end);
        ok(start.subtract(end).compareTo(each.multiply(BigDecimal.valueOf(success))) == 0,
                "減った額 " + start.subtract(end) + " と成功回数 " + success + " が合わない");
        ok(countLedger(co.id(), "WITHDRAW") == success, "台帳の件数が成功回数と合わない");
        ok(success == start.divide(each).intValue(), "成功回数 " + success + "（期待 " + start.divide(each).intValue() + "）");
    }

    private void reserve() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        Company co = found(a, CompanyType.SOLE, "TRS", now);
        sql("UPDATE " + st.companies + " SET balance = 100000, deposits_total = 100000 WHERE id = ?", co.id());
        // 自由に使える額 = 100000 − 100000 × 0.5 = 50000
        boolean over;
        try {
            bank.debit(a, "TRS", new BigDecimal("50001"), null, now);
            over = true;
        } catch (RuntimeException e) {
            over = false;
        }
        ok(!over, "保全分に食い込む出金が通った");
        bank.debit(a, "TRS", new BigDecimal("50000"), null, now);
        ok(company(co.id()).balance().compareTo(new BigDecimal("50000")) == 0, "保全分が残っていない");
    }

    private void membershipCap() throws Exception {
        long now = System.currentTimeMillis();
        UUID x = player(now);
        List<Company> four = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            UUID pres = player(now);
            Company co = found(pres, CompanyType.SOLE, "TM" + i, now);
            companies.invite(pres, co.tag(), name(x), now);
            four.add(co);
        }
        String xn = name(x);
        List<Boolean> r = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<Boolean>> fs = new ArrayList<>();
        for (Company co : four) {
            fs.add(pool.submit(() -> {
                gate.await();
                companies.accept(x, xn, co.tag(), now);
                return true;
            }));
        }
        gate.countDown();
        for (Future<Boolean> f : fs) {
            try {
                r.add(f.get(60, TimeUnit.SECONDS));
            } catch (java.util.concurrent.ExecutionException e) {
                r.add(false);
                note(e.getCause());
            }
        }
        pool.shutdownNow();
        long joined = r.stream().filter(Boolean.TRUE::equals).count();
        int count = st.db.read(c -> st.player(c, x, false).companyCount());
        int rows = st.db.read(c -> st.companiesOf(c, x).size());
        ok(joined == 3 && count == 3 && rows == 3, "加入 " + joined + "・所属数 " + count + "・行 " + rows);
    }

    private void pending() throws Exception {
        long now = System.currentTimeMillis();
        long day = Settings.DAY;
        UUID a = player(now);
        UUID b = player(now);
        Company co = found(a, CompanyType.CORPORATION, "TPD", now);
        join(co, a, b, now);

        long disband = companies.requestMajor(a, "TPD", PendingAction.Kind.DISBAND, null, now);
        ok(gov.executePending(disband, now + 3_600_000L).isEmpty(), "期限前に何か起きた");
        ok(company(co.id()).status() == CompanyStatus.ACTIVE, "期限前に解散した");
        gov.cancel(a, disband, now);
        gov.executePending(disband, now + 2 * day);
        ok(company(co.id()).status() == CompanyStatus.ACTIVE, "取り消した解散が実行された");

        long vice = companies.requestMajor(a, "TPD", PendingAction.Kind.APPOINT_VICE, name(b), now);
        parallel(8, () -> gov.executePending(vice, now + 2 * day));
        Member mb = st.db.read(c -> st.member(c, co.id(), b));
        ok(mb.rank() == Rank.VICE, "副社長になっていない: " + mb.rank());
        PendingAction pv = st.db.read(c -> st.pending(c, vice, false));
        ok(pv.status() == PendingAction.Status.DONE, "状態が DONE でない: " + pv.status());

        BigDecimal before = company(co.id()).balance();
        long large = st.db.tx(c -> {
            Company locked = st.company(c, co.id(), true);
            return gov.request(c, locked, st.member(c, co.id(), a), PendingAction.Kind.LARGE_WITHDRAW, "10000", "試験", now);
        });
        List<List<Payout>> res = parallel(8, () -> gov.executePending(large, now + 2 * day));
        long paid = res.stream().filter(l -> l != null).mapToLong(List::size).sum();
        ok(paid == 1, "大口出金の支払いが " + paid + " 回");
        ok(before.subtract(company(co.id()).balance()).compareTo(new BigDecimal("10000")) == 0, "口座の減りが 10000 でない");
    }

    private void absence() throws Exception {
        long t0 = System.currentTimeMillis();
        long day = Settings.DAY;
        UUID a = player(t0);
        UUID e = player(t0);
        UUID v = player(t0);
        Company co = found(a, CompanyType.SOLE, "TAB", t0);
        join(co, a, e, t0);
        companies.setRank(a, "TAB", name(e), Rank.EXECUTIVE, t0);
        join(co, a, v, t0 + 1000);
        sql("UPDATE " + st.members + " SET role = 'VICE' WHERE company_id = ? AND uuid = ?", co.id(), v);

        long t15 = t0 + 15 * day;
        sql("UPDATE " + st.players + " SET last_seen = ? WHERE uuid IN (?, ?)", t15 - 3_600_000L, v, e);
        gov.checkAbsence(co.id(), t15);
        ok(v.equals(company(co.id()).actingUuid()), "15日後に副社長が代行になっていない（在籍の長い幹部より副社長が先）");

        long t31 = t0 + 31 * day;
        sql("UPDATE " + st.players + " SET last_seen = ? WHERE uuid IN (?, ?)", t31 - 3_600_000L, v, e);
        gov.checkAbsence(co.id(), t31);
        Member mv = st.db.read(c -> st.member(c, co.id(), v));
        Member ma = st.db.read(c -> st.member(c, co.id(), a));
        ok(mv.rank() == Rank.PRESIDENT, "31日後に副社長が社長になっていない: " + mv.rank());
        ok(ma.rank() == Rank.VICE, "元社長が副社長になっていない: " + ma.rank());
        ok(company(co.id()).actingUuid() == null, "交代後も代行が残っている");
    }

    private void fee() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        Company co = found(a, CompanyType.SOLE, "TFE", now);
        sql("UPDATE " + st.companies + " SET balance = 0 WHERE id = ?", co.id());
        for (int i = 0; i < 3; i++) {
            gov.chargeFee(co.id(), company(co.id()).nextFeeAt());
        }
        ok(company(co.id()).status() == CompanyStatus.DORMANT, "3回未払いで休眠になっていない: " + company(co.id()).status());
        sql("UPDATE " + st.companies + " SET balance = 5000 WHERE id = ?", co.id());
        gov.chargeFee(co.id(), company(co.id()).nextFeeAt());
        Company back = company(co.id());
        ok(back.status() == CompanyStatus.ACTIVE && back.unpaidCount() == 0, "払ったのに戻らない: " + back.status() + " " + back.unpaidCount());
        sql("UPDATE " + st.companies + " SET balance = 0 WHERE id = ?", co.id());
        for (int i = 0; i < 6; i++) {
            Company cur = company(co.id());
            if (cur.dissolved()) {
                break;
            }
            gov.chargeFee(co.id(), cur.nextFeeAt());
        }
        ok(company(co.id()).dissolved(), "6回未払いで清算されていない");
        int count = st.db.read(c -> st.player(c, a, false).companyCount());
        ok(count == 0, "清算後も所属数が残っている: " + count);
    }

    private void dailyLimit() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        UUID e = player(now);
        Company co = found(a, CompanyType.SOLE, "TDL", now);
        join(co, a, e, now);
        companies.setRank(a, "TDL", name(e), Rank.EXECUTIVE, now);
        sql("UPDATE " + st.companies + " SET balance = 100000 WHERE id = ?", co.id());
        // 幹部の既定の上限（1日 50,000）を使う
        bank.debit(e, "TDL", new BigDecimal("40000"), null, now);
        boolean over;
        try {
            bank.debit(e, "TDL", new BigDecimal("15000"), null, now);
            over = true;
        } catch (RuntimeException ex) {
            over = false;
        }
        ok(!over, "上限を超える出金が通った");
        bank.debit(e, "TDL", new BigDecimal("15000"), null, now + Settings.DAY);
    }

    private void liquidationOnce() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        Company co = found(a, CompanyType.CORPORATION, "TLQ", now);
        List<List<Payout>> r = parallel(6, () -> st.db.tx(c -> gov.liquidate(c, st.company(c, co.id(), true), now, "試験")));
        long payouts = r.stream().filter(p -> p != null).mapToLong(List::size).sum();
        ok(payouts == 1, "清算の支払いが " + payouts + " 回");
        ok(countLedger(co.id(), "LIQUIDATION") == 1, "清算の台帳が1行でない");
        ok(company(co.id()).dissolved(), "解散済みになっていない");
    }

    // ------------------------------------------------------------------ 第2段以降

    private void payroll() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        UUID e = player(now);
        UUID t = player(now);
        Company co = found(a, CompanyType.SOLE, "TPY", now);
        join(co, a, e, now);
        join(co, a, t, now);
        companies.setRank(a, "TPY", name(t), Rank.TRAINEE, now);
        sv.payroll.setSalary(a, "TPY", "平社員", new BigDecimal("3000"));
        sv.payroll.setSalary(a, "TPY", "社長", new BigDecimal("5000"));
        sv.payroll.setSalary(a, "TPY", "見習い", new BigDecimal("1000"));
        sv.payroll.configure(a, "TPY", "on", "", now);
        // 会社ごとの古い値が残っていても、共通の下限（60分）を使う
        sql("UPDATE " + st.prefix + "payroll SET min_minutes = 0 WHERE company_id = ?", co.id());
        sv.payroll.addActivity(List.of(a, e), 60, now + 3_600_000L);
        sql("UPDATE " + st.companies + " SET balance = 6000 WHERE id = ?", co.id());
        long next = st.db.read(c -> st.one(c, "SELECT next_run_at FROM " + st.prefix + "payroll WHERE company_id = ?", rs -> rs.getLong(1), co.id()));
        List<Payout> ps = sv.payroll.runDue(next);
        ok(ps.size() == 1 && ps.get(0).to().equals(e) && eq(ps.get(0).amount(), "3000"), "平社員だけに 3000 払うはず: " + ps);
        List<String> st1 = st.db.read(c -> st.list(c, "SELECT CONCAT(uuid, ':', status) FROM " + st.prefix + "payslips WHERE company_id = ?",
                rs -> rs.getString(1), co.id()));
        ok(st1.contains(t + ":SKIPPED") && st1.contains(e + ":PAID") && st1.contains(a + ":UNPAID"), "明細が想定と違う: " + st1);
        ok(company(co.id()).payrollStreak() == 1, "未払いの連続が 1 でない");
        ok(sv.payroll.runDue(next).isEmpty(), "同じ期間を2回払った");
    }

    private void buyback() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        UUID e = player(now);
        Company co = found(a, CompanyType.SOLE, s.preset("製造業"), "TBB", now);
        join(co, a, e, now);
        sv.buyback.add(a, "TBB", new ItemStack(Material.DIAMOND), new BigDecimal("100"), 10, 1, now);
        BuybackService.Delivery d = sv.buyback.deliver(e, "TBB",
                new ItemStack[] {new ItemStack(Material.DIAMOND, 15), new ItemStack(Material.DIRT, 5)}, now);
        ok(eq(d.paid(), "1000"), "支払いが 1000 でない: " + d.paid());
        int leftDia = 0;
        int leftDirt = 0;
        for (ItemStack it : d.leftovers()) {
            if (it.getType() == Material.DIAMOND) {
                leftDia += it.getAmount();
            } else if (it.getType() == Material.DIRT) {
                leftDirt += it.getAmount();
            }
        }
        ok(leftDia == 5 && leftDirt == 5, "返る品が違う: ダイヤ " + leftDia + " 土 " + leftDirt);
        byte[] data = st.db.read(c -> sv.vault.page(c, co.id(), 1, false).data());
        int inVault = 0;
        for (ItemStack it : ItemCodec.decode(data, 54)) {
            if (it != null && it.getType() == Material.DIAMOND) {
                inVault += it.getAmount();
            }
        }
        ok(inVault == 10, "倉庫のダイヤが 10 でない: " + inVault);
        ok(eq(company(co.id()).balance(), "49000"), "口座が 49000 でない: " + company(co.id()).balance());
        sql("UPDATE " + st.prefix + "buyback SET quota = 0 WHERE company_id = ?", co.id());
        String tok = st.db.tx(c -> sv.vault.takeLock(c, co.id(), 1, a, "test", now));
        BuybackService.Delivery d2 = sv.buyback.deliver(e, "TBB", new ItemStack[] {new ItemStack(Material.DIAMOND, 5)}, now);
        ok(d2.paid().signum() == 0 && d2.leftovers().size() == 1, "開いているページに入った");
        // 自分が開いているページへの納品も断る（開いている画面の保存とぶつかって複製になるため）
        BuybackService.Delivery d3 = sv.buyback.deliver(a, "TBB", new ItemStack[] {new ItemStack(Material.DIAMOND, 5)}, now);
        ok(d3.paid().signum() == 0 && d3.leftovers().size() == 1, "自分が開いているページに納品できた");
        sv.vault.release(co.id(), 1, tok);
    }

    private void shares() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        UUID b = player(now);
        Company co = found(a, CompanyType.CORPORATION, "TSH", now);
        ok(hold(co.id(), Holder.player(a)) == 1000, "設立時に 1000 株を持っていない");
        long offer = sv.stocks.offer(a, false, "TSH", name(b), 400, new BigDecimal("40000"), now);
        ok(hold(co.id(), Holder.player(a)) == 600, "申し込み中の株を預かっていない");
        sv.stocks.accept(b, false, offer, new BigDecimal("40000"), now);
        List<Payout> ps = sv.stocks.decide(a, offer, true, now);
        ok(eq(sumPayouts(ps, a), "40000") && hold(co.id(), Holder.player(b)) == 400, "譲渡の代金か株が合わない");
        ok(fails(() -> sv.stocks.declareDividend(a, "TSH", new BigDecimal("10000"), now)), "資本金まで配当できてしまう");
        sql("UPDATE " + st.companies + " SET capital = 100000 WHERE id = ?", co.id());
        long div = sv.stocks.declareDividend(a, "TSH", new BigDecimal("10000"), now);
        List<Payout> dp = gov.executePending(div, now + 2 * Settings.DAY);
        ok(eq(sumPayouts(dp, a), "6000") && eq(sumPayouts(dp, b), "4000"), "配当の按分が違う: " + dp);
        sql("UPDATE " + st.companies + " SET balance = 100000 WHERE id = ?", co.id());
        List<Payout> lp = st.db.tx(c -> gov.liquidate(c, st.company(c, co.id(), true), now, "試験"));
        ok(eq(sumPayouts(lp, a), "60000") && eq(sumPayouts(lp, b), "40000"), "残余財産の按分が違う: " + lp);
    }

    private void meeting() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        UUID b = player(now);
        Company co = found(a, CompanyType.CORPORATION, "TMT", now);
        st.db.tx(c -> {
            sv.stocks.addShares(c, co.id(), Holder.player(a), -300);
            sv.stocks.addShares(c, co.id(), Holder.player(b), 300);
            return null;
        });
        long m = sv.meetings.propose(b, "TMT", net.domcraft.domcompany.service.MeetingService.Kind.DISSOLVE, new String[0], now);
        sv.meetings.vote(a, false, m, true, now);
        sv.meetings.vote(b, false, m, false, now);
        List<Payout> ps = sv.meetings.closeDue(now + 3 * Settings.DAY);
        ok(company(co.id()).dissolved(), "賛成 70% で解散が可決されていない");
        ok(eq(sumPayouts(ps, a), "210000") && eq(sumPayouts(ps, b), "90000"), "解散時の按分が違う: " + ps);

        Company q = found(a, CompanyType.CORPORATION, "TMQ", now);
        long m2 = sv.meetings.propose(a, "TMQ", net.domcraft.domcompany.service.MeetingService.Kind.ELECT, new String[] {name(b)}, now);
        sv.meetings.closeDue(now + 3 * Settings.DAY);
        String status = st.db.read(c -> st.one(c, "SELECT status FROM " + st.prefix + "meetings WHERE id = ?", rs -> rs.getString(1), m2));
        ok("NO_QUORUM".equals(status), "投票なしなのに " + status);
        ok(q.id() > 0, "");
    }

    private void marketConcurrency() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        Company co = found(a, CompanyType.CORPORATION, "TMK", now);
        sv.market.decideListing(null, "TMK", true, new BigDecimal("100"), null, now);
        sv.market.place(a, false, "TMK", false, 500, new BigDecimal("100"), BigDecimal.ZERO, now);
        List<UUID> buyers = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) {
            buyers.add(player(now));
        }
        java.util.concurrent.atomic.AtomicInteger idx = new java.util.concurrent.atomic.AtomicInteger();
        List<MarketService.Placed> rs = parallel(10, () -> sv.market.place(buyers.get(idx.getAndIncrement()), false, "TMK", true, 100,
                new BigDecimal("100"), new BigDecimal("10000"), now));
        long sum = st.db.read(c -> st.one(c, "SELECT COALESCE(SUM(amount), 0) FROM " + st.prefix + "shares WHERE company_id = ?", r -> r.getLong(1), co.id()));
        long resting = st.db.read(c -> st.one(c, "SELECT COALESCE(SUM(remaining), 0) FROM " + st.prefix + "orders WHERE company_id = ? AND side = 'SELL' AND status = 'OPEN'",
                r -> r.getLong(1), co.id()));
        ok(sum + resting == 1000, "株の合計が合わない: 名簿 " + sum + " + 売り注文 " + resting);
        BigDecimal escrow = st.db.read(c -> st.one(c, "SELECT COALESCE(SUM(escrow), 0) FROM " + st.prefix + "orders WHERE company_id = ? AND side = 'BUY' AND status = 'OPEN'",
                r -> r.getBigDecimal(1), co.id()));
        long filled = rs.stream().filter(r -> r != null).mapToLong(MarketService.Placed::filled).sum();
        BigDecimal toSeller = BigDecimal.ZERO;
        for (MarketService.Placed r : rs) {
            if (r != null) {
                toSeller = toSeller.add(sumPayouts(r.payouts(), a));
            }
        }
        ok(filled == 500, "約定が 500 株でない: " + filled);
        ok(escrow.add(new BigDecimal("50000")).compareTo(new BigDecimal("100000")) == 0, "買いの預かり金が合わない: " + escrow);
        ok(eq(toSeller, "49500"), "売り手の受取（手数料 1% 引き）が 49500 でない: " + toSeller);
        ok(rs.stream().filter(r -> r == null).count() == 0, "注文が失敗した");
    }

    private void tob() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        UUID b1 = player(now);
        UUID x = player(now);
        Company co = found(a, CompanyType.CORPORATION, "TTB", now);
        sv.market.decideListing(null, "TTB", true, new BigDecimal("100"), null, now);
        st.db.tx(c -> {
            sv.stocks.addShares(c, co.id(), Holder.player(a), -100);
            sv.stocks.addShares(c, co.id(), Holder.player(b1), 100);
            return null;
        });
        long id = sv.market.launchTob(x, false, "TTB", new BigDecimal("120"), 200, 1, new BigDecimal("24000"), now);
        sv.market.tender(a, false, id, 300, now);
        sv.market.tender(b1, false, id, 100, now);
        List<Payout> ps = sv.market.settleTobs(now + 2 * Settings.DAY);
        ok(hold(co.id(), Holder.player(x)) == 200, "買付者が 200 株持っていない");
        ok(hold(co.id(), Holder.player(a)) == 750, "按分の残りが戻っていない: " + hold(co.id(), Holder.player(a)));
        ok(eq(sumPayouts(ps, a), "18000") && eq(sumPayouts(ps, b1), "6000"), "代金が違う: " + ps);
    }

    private void finance() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        UUID d = player(now);
        Company co = found(a, CompanyType.CORPORATION, s.preset("金融業"), "TBK", now);
        sv.finance.deposit(d, "TBK", new BigDecimal("100000"), now);
        ok(eq(company(co.id()).depositsTotal(), "100000"), "預金残高が増えていない");
        ok(fails(() -> bank.debit(a, "TBK", new BigDecimal("360000"), null, now)), "保全分に食い込む出金が通った");
        sv.finance.setRate(a, "TBK", new BigDecimal("1"), now);
        long next = st.db.read(c -> st.one(c, "SELECT next_interest_at FROM " + st.companies + " WHERE id = ?", rs -> rs.getLong(1), co.id()));
        sv.finance.payInterest(next);
        BigDecimal principal = st.db.read(c -> st.one(c, "SELECT principal FROM " + st.prefix + "deposits WHERE company_id = ? AND uuid = ?",
                rs -> rs.getBigDecimal(1), co.id(), d));
        ok(eq(principal, "101000"), "利息が元本に付いていない: " + principal);
        Payout w = sv.finance.withdraw(d, "TBK", new BigDecimal("101000"), now);
        ok(eq(w.amount(), "101000") && eq(company(co.id()).depositsTotal(), "0"), "払い戻しが合わない");
        sv.finance.deposit(d, "TBK", new BigDecimal("100000"), now);
        sql("UPDATE " + st.companies + " SET balance = 50000 WHERE id = ?", co.id());
        ok(fails(() -> sv.finance.withdraw(d, "TBK", new BigDecimal("100000"), now)), "残高不足なのに払い戻せた");
        List<Payout> lp = st.db.tx(c -> gov.liquidate(c, st.company(c, co.id(), true), now, "試験"));
        ok(eq(sumPayouts(lp, d), "50000") && sumPayouts(lp, a).signum() == 0, "清算で預金者が先に返されていない: " + lp);
    }

    private void loans() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        UUID p = player(now);
        Company bankCo = found(a, CompanyType.CORPORATION, s.preset("金融業"), "TLN", now);
        long id = sv.finance.offerLoan(a, "TLN", name(p), new BigDecimal("10000"), new BigDecimal("1"), 4, now);
        Payout out = sv.finance.acceptLoan(p, false, id, now);
        BigDecimal pending = st.db.read(c -> st.one(c, "SELECT COALESCE(SUM(amount),0) FROM " + st.prefix + "payouts WHERE uuid = ? AND memo = ?", rs -> rs.getBigDecimal(1), p, "借入 #" + id));
        ok(out == null && eq(pending, "10000") && eq(company(bankCo.id()).balance(), "290000"), "貸し出しが合わない");
        for (int w = 1; w <= 3; w++) {
            List<net.domcraft.domcompany.service.FinanceService.Collection> cols = sv.finance.collectDue(now + w * 7 * Settings.DAY + 1000);
            ok(cols.size() == 1, w + " 週目の取り立てが " + cols.size() + " 件");
            sv.finance.applyCollection(cols.get(0), false, now);
        }
        String status = st.db.read(c -> st.one(c, "SELECT status FROM " + st.prefix + "loans WHERE id = ?", rs -> rs.getString(1), id));
        ok("DEFAULT".equals(status), "3回落として貸し倒れになっていない: " + status);
        ok(sv.finance.credit(name(p)).get(1).contains("貸し倒れ §f1"), "信用記録に出ていない");

        UUID b = player(now);
        Company borrower = found(b, CompanyType.SOLE, "TLB", now);
        long id2 = sv.finance.offerLoan(a, "TLN", "company:TLB", new BigDecimal("20000"), new BigDecimal("0"), 2, now);
        sv.finance.acceptLoan(b, true, id2, now);
        ok(eq(company(borrower.id()).balance(), "70000"), "会社への貸し出しが入っていない");
        sv.finance.collectDue(now + 7 * Settings.DAY + 1000);
        ok(eq(company(borrower.id()).balance(), "60000"), "会社の返済が引かれていない: " + company(borrower.id()).balance());

        // 取り立て中は次を作らない・時間切れの古い取り立ての結果は新しい取り立てに効かず、引いた分は返す
        UUID q = player(now);
        long id3 = sv.finance.offerLoan(a, "TLN", name(q), new BigDecimal("7000"), new BigDecimal("0"), 7, now);
        sv.finance.acceptLoan(q, false, id3, now);
        // 3週遅れ（返済日が2回分たまっている）。1回目の取り立ての結果が返るまで、2回目は作らない
        long late = now + 21 * Settings.DAY + 1000;
        List<net.domcraft.domcompany.service.FinanceService.Collection> ca = sv.finance.collectDue(late);
        ok(ca.size() == 1, "遅れている貸付の取り立てが作られない");
        ok(sv.finance.collectDue(late + 1).isEmpty(), "取り立て中なのに次の取り立てが作られた");
        // 10分返ってこなければ印を外し（運営に記録）、次の取り立てを作る
        List<net.domcraft.domcompany.service.FinanceService.Collection> cb = sv.finance.collectDue(late + 11 * 60 * 1000L);
        ok(cb.size() == 1, "時間切れのあとに次の取り立てが作られない");
        Payout back = sv.finance.applyCollection(ca.get(0), true, now);
        ok(back != null && eq(back.amount(), "1000"), "古い取り立てで引いた分が返されない: " + back);
        ok(sv.finance.applyCollection(cb.get(0), true, now) == null, "新しい取り立てが返金になった");
        ok(eq(sv.finance.remaining(id3), "6000"), "新しい取り立ての返済が反映されていない: " + sv.finance.remaining(id3));
    }

    // 0.9.0: mailbox は送信先を記録する差し替え。Vault は claim/apply の actual で代える。
    private final List<UUID> contractRecipients = new ArrayList<>();
    private BigDecimal loanAmount(long id, String column) throws Exception {
        return st.db.read(c -> st.one(c, "SELECT " + column + " FROM " + st.prefix + "loans WHERE id = ?", rs -> rs.getBigDecimal(1), id));
    }
    private String loanStatus(long id) throws Exception {
        return st.db.read(c -> st.one(c, "SELECT status FROM " + st.prefix + "loans WHERE id = ?", rs -> rs.getString(1), id));
    }
    private long newLoan(UUID officer, String bankTag, UUID borrower, RepayMode mode, int days, Integer periods,
                         UUID guarantor, String collateral, long now) throws Exception {
        return sv.finance.offerLoan(officer, bankTag, name(borrower), new BigDecimal("1000"), new BigDecimal("1"), days,
                periods, mode, guarantor == null ? null : name(guarantor), new BigDecimal(collateral), now);
    }
    private void loanMath() throws Exception {
        ok(eq(FinanceService.installment(new BigDecimal("10000"), BigDecimal.ONE, 4), "2562.82"), "1回1%の元利均等が違う");
        ok(eq(FinanceService.interest(new BigDecimal("100.01"), BigDecimal.ONE), "1.01"), "利息の切上げが違う");
        sv.finance.validateTerms(BigDecimal.TEN, new BigDecimal("10"), 14, 2, RepayMode.AMORTIZED, BigDecimal.ZERO);
        ok(fails(() -> sv.finance.validateTerms(BigDecimal.TEN, new BigDecimal("10.01"), 14, 2, RepayMode.AMORTIZED, BigDecimal.ZERO)), "週換算の上限を超えた");
        sv.finance.validateTerms(BigDecimal.TEN, new BigDecimal("10"), 2, null, RepayMode.INTEREST_ONLY, BigDecimal.ZERO);
        ok(fails(() -> sv.finance.validateTerms(BigDecimal.TEN, new BigDecimal("10.01"), 2, null, RepayMode.INTEREST_ONLY, BigDecimal.ZERO)), "1日換算の上限を超えた");
        for (int days : new int[] {0, s.loanIntervalDaysMax + 1}) ok(fails(() -> sv.finance.validateTerms(BigDecimal.TEN, BigDecimal.ZERO, days, 1, RepayMode.AMORTIZED, BigDecimal.ZERO)), "間隔の範囲外が通った");
        ok(fails(() -> sv.finance.validateTerms(BigDecimal.TEN, BigDecimal.ZERO, 1, s.loanMaxWeeks + 1, RepayMode.AMORTIZED, BigDecimal.ZERO)), "最大回数を超えた");
        ok(fails(() -> sv.finance.validateTerms(BigDecimal.TEN, BigDecimal.ZERO, 1, 1, RepayMode.AMORTIZED, new BigDecimal("11"))), "元本以上の担保が通った");
    }
    private void loanConsent() throws Exception {
        long now = System.currentTimeMillis(); UUID a = player(now), b = player(now), g = player(now);
        Company bankCo = found(a, CompanyType.CORPORATION, s.preset("金融業"), "LCO", now);
        var normalMailbox = new MailboxBridge() {
            @Override public boolean available() { return true; }
            @Override public void send(UUID to, String name, String bank, long id, ItemStack book, int days) { contractRecipients.add(to); }
        };
        sv.finance.setMailbox(new MailboxBridge() { @Override public boolean available() { return false; } });
        try { ok(fails(() -> newLoan(a, "LCO", b, RepayMode.AMORTIZED, 2, 2, null, "0", now)), "mailbox なしで申し出られた"); }
        finally { sv.finance.setMailbox(normalMailbox); }
        ok(fails(() -> newLoan(a, "LCO", b, RepayMode.AMORTIZED, 2, 2, a, "0", now)), "本人が保証人になれた");
        ok(fails(() -> newLoan(a, "LCO", b, RepayMode.AMORTIZED, 2, 2, b, "0", now)), "借り手が保証人になれた");
        long id = newLoan(a, "LCO", b, RepayMode.AMORTIZED, 2, 2, g, "100", now);
        ok(contractRecipients.contains(b) && contractRecipients.contains(g), "借り手と保証人へ契約書が送られていない");
        ok(fails(() -> sv.finance.confirmLoan(a, id, BigDecimal.ZERO, now)), "無関係な人が同意できた");
        ok(fails(() -> sv.finance.confirmLoan(b, id, BigDecimal.ZERO, now)), "担保不足で同意できた");
        var first = sv.finance.confirmLoan(b, id, new BigDecimal("100"), now);
        ok(!first.active() && "OFFERED".equals(loanStatus(id)) && eq(loanAmount(id, "collateral_held"), "100"), "保証人を待たず成立した・担保が違う");
        sql("UPDATE " + st.companies + " SET balance = 0 WHERE id = ?", bankCo.id());
        var wait = sv.finance.confirmLoan(g, id, BigDecimal.ZERO, now);
        ok(!wait.active() && eq(loanAmount(id, "collateral_held"), "100"), "資金不足で担保が消えた");
        sql("UPDATE " + st.companies + " SET balance = 10000 WHERE id = ?", bankCo.id());
        ok(sv.finance.confirmLoan(g, id, BigDecimal.ZERO, now).active(), "資金を戻しても成立しない");
        long due = st.db.read(c -> st.one(c, "SELECT next_due_at FROM " + st.prefix + "loans WHERE id = ?", rs -> rs.getLong(1), id));
        ok(due == now + 2 * Settings.DAY && eq(company(bankCo.id()).balance(), "9000"), "返済間隔・出金が違う");
        ok(contractRecipients.contains(a), "銀行の社長へ控えがない");
        ok(fails(() -> sv.finance.confirmLoan(b, id, new BigDecimal("100"), now)), "成立済み契約へ再同意できた");
        // 満期の無い会社借入でも担保を自由資金から預かり、失効で返す。
        UUID owner = player(now); Company bc = found(owner, CompanyType.SOLE, "LCC", now);
        long companyOffer = sv.finance.offerLoan(a, "LCO", "company:LCC", new BigDecimal("1000"), BigDecimal.ZERO, 2, null,
                RepayMode.INTEREST_ONLY, name(g), new BigDecimal("50"), now);
        sv.finance.confirmLoan(owner, companyOffer, BigDecimal.ZERO, now);
        ok(eq(company(bc.id()).balance(), "49950"), "会社の担保を引いていない");
        long exp = newLoan(a, "LCO", b, RepayMode.AMORTIZED, 2, 1, g, "80", now);
        sv.finance.confirmLoan(b, exp, new BigDecimal("80"), now);
        sv.finance.expireOffers(now + s.offerMillis + 1);
        ok("EXPIRED".equals(loanStatus(exp)) && eq(loanAmount(exp, "collateral_held"), "0"), "失効・担保の返却が違う");
        BigDecimal returned = st.db.read(c -> st.one(c, "SELECT COALESCE(SUM(amount),0) FROM " + st.prefix + "payouts WHERE uuid = ? AND memo = ?", rs -> rs.getBigDecimal(1), b, "担保の返却 #" + exp));
        ok(eq(returned, "80") && eq(company(bc.id()).balance(), "50000"), "失効時の個人・会社への返却が違う");
    }
    private void interestOnlyLoan() throws Exception {
        long now = System.currentTimeMillis(); UUID a = player(now), b = player(now);
        found(a, CompanyType.CORPORATION, s.preset("金融業"), "LIO", now);
        long id = newLoan(a, "LIO", b, RepayMode.INTEREST_ONLY, 2, null, null, "0", now);
        sv.finance.confirmLoan(b, id, BigDecimal.ZERO, now);
        sql("UPDATE " + st.prefix + "loans SET next_due_at = ? WHERE id = ?", now, id);
        var col = sv.finance.collectDue(now).stream().filter(v -> v.loanId() == id).findFirst().orElseThrow();
        ok(eq(col.amount(), "10"), "利息額が違う");
        sv.finance.applyCollection(col, true, now);
        ok(eq(sv.finance.remaining(id), "1000"), "利息支払で元本が減った");
        sql("UPDATE " + st.prefix + "loans SET next_due_at = ? WHERE id = ?", now, id);
        col = sv.finance.collectDue(now).stream().filter(v -> v.loanId() == id).findFirst().orElseThrow();
        sv.finance.applyCollection(col, false, now);
        ok(eq(sv.finance.remaining(id), "1010"), "未払い利息を元本に加算していない");
        ok(fails(() -> sv.finance.repay(b, false, id, new BigDecimal("1000"), now)), "利息のみの一部返済が通った");
        sv.finance.repay(b, false, id, new BigDecimal("1010"), now);
        ok("DONE".equals(loanStatus(id)), "全額一括で完済していない");
    }
    private void loanRecovery() throws Exception {
        long now = System.currentTimeMillis(); UUID a = player(now), b = player(now), g = player(now), other = player(now);
        Company bankCo = found(a, CompanyType.CORPORATION, s.preset("金融業"), "LRC", now);
        Company depositBank = found(other, CompanyType.CORPORATION, s.preset("金融業"), "LRD", now);
        Company owned = found(b, CompanyType.SOLE, "LRB", now);
        Company guaranteeCompany = found(g, CompanyType.SOLE, "LRG", now);
        long id = newLoan(a, "LRC", b, RepayMode.AMORTIZED, 2, 1, g, "100", now);
        sv.finance.confirmLoan(b, id, new BigDecimal("100"), now); sv.finance.confirmLoan(g, id, BigDecimal.ZERO, now);
        // 元本支払いはすでに受領したものとして、回収の各段に別の額を置く。
        sql("UPDATE " + st.prefix + "payouts SET delivered_at = ? WHERE uuid = ?", now, b);
        sv.finance.deposit(b, "LRD", new BigDecimal("200"), now);
        sv.ops.enqueue(List.of(new Payout(bankCo.id(), b, new BigDecimal("150"), false, "回収試験")), now);
        sql("UPDATE " + st.companies + " SET balance = 100 WHERE id = ?", owned.id());
        sql("UPDATE " + st.companies + " SET balance = 50 WHERE id = ?", guaranteeCompany.id());
        sql("UPDATE " + st.prefix + "loans SET status = 'DEFAULT', remaining = 2000, debt_remaining = 2000 WHERE id = ?", id);
        BigDecimal before = company(bankCo.id()).balance();
        st.db.tx(c -> sv.finance.debts().collect(c, id, now));
        ok(eq(loanAmount(id, "debt_remaining"), "1900") && eq(company(bankCo.id()).balance().subtract(before), "100"), "担保が最初に回収されていない");
        var r = sv.finance.debts().claim(now).stream().filter(v -> v.loanId() == id).findFirst().orElseThrow();
        ok(r.uuid().equals(b) && eq(company(depositBank.id()).depositsTotal(), "200"), "所持金より先に預金が回収された");
        sv.finance.debts().apply(r, new BigDecimal("250"), now);
        ok(eq(loanAmount(id, "debt_remaining"), "1200") && eq(company(owned.id()).balance(), "0"), "借り手の資産の回収順・残額が違う");
        ok(eq(company(depositBank.id()).depositsTotal(), "0"), "預金総額が減っていない");
        var gr = sv.finance.debts().claim(now + 1).stream().filter(v -> v.loanId() == id).findFirst().orElseThrow();
        ok(gr.uuid().equals(g), "借り手の後に保証人へ進んでいない");
        sv.finance.debts().apply(gr, new BigDecimal("300"), now + 1);
        ok(eq(loanAmount(id, "debt_remaining"), "850") && eq(company(guaranteeCompany.id()).balance(), "0"), "保証人と残債が違う");
        List<String> memos = st.db.read(c -> st.list(c, "SELECT memo FROM " + st.ledger + " WHERE company_id = ? AND kind IN ('LOAN_COLLATERAL','LOAN_RECOVERY') ORDER BY id", rs -> rs.getString(1), bankCo.id()));
        ok(memos.size() == 7 && memos.get(0).contains("担保") && memos.get(1).contains("所持金") && memos.get(2).contains("預金")
                && memos.get(3).contains("受け取り待ち") && memos.get(4).contains("LRB") && memos.get(5).contains("所持金") && memos.get(6).contains("LRG"), "台帳の回収順が違う: " + memos);
        // 別の台にオンラインなら所持金を引かず、ログインした台が印を取得する。
        sql("UPDATE " + st.players + " SET online_server = 'another-server' WHERE uuid = ?", b);
        st.db.tx(c -> sv.finance.debts().collect(c, id, now + 2));
        ok(sv.finance.debts().claim(now + 2).stream().noneMatch(v -> v.loanId() == id), "別の台の所持金を回収しようとした");
        sql("UPDATE " + st.players + " SET online_server = ? WHERE uuid = ?", s.serverName, b);
        var again = sv.finance.debts().claim(now + 3).stream().filter(v -> v.loanId() == id).findFirst().orElseThrow();
        sv.finance.debts().apply(again, new BigDecimal("850"), now + 3);
        ok(eq(loanAmount(id, "debt_remaining"), "0"), "再回収で残債が消えない");
    }
    private void loanBlocked() throws Exception {
        long now = System.currentTimeMillis(); UUID a = player(now), b = player(now), g = player(now), linked = player(now), free = player(now);
        found(a, CompanyType.CORPORATION, s.preset("金融業"), "LBL", now);
        found(b, CompanyType.SOLE, "LBC", now);
        long id = newLoan(a, "LBL", b, RepayMode.AMORTIZED, 2, 1, g, "0", now);
        sql("UPDATE " + st.prefix + "loans SET status = 'DEFAULT', debt_remaining = 500 WHERE id = ?", id);
        sql("UPDATE " + st.players + " SET ip_hash = REPEAT('b',64) WHERE uuid IN (?, ?)", b, linked);
        ok(st.db.read(c -> sv.finance.debts().blocked(c, b)) && st.db.read(c -> sv.finance.debts().blocked(c, g)) && st.db.read(c -> sv.finance.debts().blocked(c, linked)), "本人・保証人・同じ回線の blocked が違う");
        ok(eq(st.db.read(c -> sv.finance.debts().outstanding(c, linked)), "0") && !st.db.read(c -> sv.finance.debts().blocked(c, free)), "同じ回線の分が本人の借金に足された・NULL回線が一致した");
        ok(fails(() -> companies.validateCreate(b, "NEW", "新会社")), "借金がある本人の設立が通った");
        companies.validateCreate(linked, "NEW", "新会社");
        Company joining = found(free, CompanyType.SOLE, "LBJ", now); companies.invite(free, "LBJ", name(g), now);
        ok(fails(() -> companies.accept(g, name(g), "LBJ", now)), "保証債務がある人の入社が通った");
        ok(fails(() -> sv.finance.requestLoan(linked, false, "LBL", BigDecimal.TEN, RepayMode.AMORTIZED, 2, 1, now)), "blocked の依頼が通った");
        ok(fails(() -> newLoan(a, "LBL", linked, RepayMode.AMORTIZED, 2, 1, null, "0", now)), "同じ回線で blocked の相手へ貸せた");
        ok(fails(() -> newLoan(a, "LBL", free, RepayMode.AMORTIZED, 2, 1, g, "0", now)), "blocked の保証人を指定できた");
        ok(fails(() -> sv.finance.offerLoan(a, "LBL", "company:LBC", BigDecimal.TEN, BigDecimal.ZERO, 2, 1, RepayMode.AMORTIZED, null, BigDecimal.ZERO, now)), "blocked の社長の会社に貸せた");
        sql("UPDATE " + st.prefix + "loans SET debt_remaining = 0 WHERE id = ?", id);
        ok(!st.db.read(c -> sv.finance.debts().blocked(c, linked)), "完済後も blocked");
    }
    private void loanRequests() throws Exception {
        long now = System.currentTimeMillis(); UUID a = player(now), b = player(now);
        found(a, CompanyType.CORPORATION, s.preset("金融業"), "LRQ", now);
        long request = sv.finance.requestLoan(b, false, "LRQ", new BigDecimal("500"), RepayMode.INTEREST_ONLY, 3, null, now);
        ok(fails(() -> sv.finance.requestLoan(b, false, "LRQ", BigDecimal.TEN, RepayMode.AMORTIZED, 2, 1, now)), "同一銀行への重複依頼が通った");
        ok(sv.finance.requests(a, "LRQ", now).size() == 2, "銀行に依頼が出ない");
        long id = sv.finance.offerRequest(a, "LRQ", request, BigDecimal.ONE, null, BigDecimal.ZERO, now);
        Object[] answered = st.db.read(c -> st.one(c, "SELECT status, loan_id FROM " + st.prefix + "loan_requests WHERE id = ?", rs -> new Object[] {rs.getString(1), rs.getLong(2)}, request));
        ok("ANSWERED".equals(answered[0]) && (Long) answered[1] == id && eq(loanAmount(id, "principal"), "500"), "ANSWERED・元本が違う");
        long cancelled = sv.finance.requestLoan(b, false, "LRQ", BigDecimal.TEN, RepayMode.AMORTIZED, 2, 1, now);
        sv.finance.resolveRequest(b, cancelled, false, now);
        long rejected = sv.finance.requestLoan(b, false, "LRQ", BigDecimal.TEN, RepayMode.AMORTIZED, 2, 1, now);
        sv.finance.resolveRequest(a, rejected, true, now);
        long expired = sv.finance.requestLoan(b, false, "LRQ", BigDecimal.TEN, RepayMode.AMORTIZED, 2, 1, now);
        sv.finance.expireOffers(now + s.requestMillis + 1);
        for (Object[] check : new Object[][] {{cancelled, "CANCELLED"}, {rejected, "REJECTED"}, {expired, "EXPIRED"}}) {
            String status = st.db.read(c -> st.one(c, "SELECT status FROM " + st.prefix + "loan_requests WHERE id = ?", rs -> rs.getString(1), check[0]));
            ok(check[1].equals(status), "依頼の状態が違う: " + status);
        }
        // 全体の OPEN 上限をテスト。1人が作れる会社数上限に依存させない。
        for (int i = 0; i <= s.requestMaxOpen; i++) {
            UUID owner = player(now); String tag = "RQ" + Integer.toString(i, 36).toUpperCase(java.util.Locale.ROOT);
            found(owner, CompanyType.CORPORATION, s.preset("金融業"), tag, now);
            if (i < s.requestMaxOpen) sv.finance.requestLoan(b, false, tag, BigDecimal.TEN, RepayMode.AMORTIZED, 2, 1, now);
            else ok(fails(() -> sv.finance.requestLoan(b, false, tag, BigDecimal.TEN, RepayMode.AMORTIZED, 2, 1, now)), "全体の依頼上限を超えた");
        }
    }
    private void contractBook() throws Exception {
        ContractBook.LoanView view = new ContractBook.LoanView(123, "とても長い銀行の表示名を著者の制限に合わせる", "借り手", "保証人", new BigDecimal("1000"),
                BigDecimal.ONE, 2, 4, RepayMode.AMORTIZED, new BigDecimal("256.29"), new BigDecimal("100"), System.currentTimeMillis() + s.offerMillis);
        ItemStack item = ContractBook.build(view, s); var meta = (org.bukkit.inventory.meta.BookMeta) item.getItemMeta();
        ok(item.getType() == Material.WRITTEN_BOOK && meta.getPageCount() >= 9, "契約書が本になっていない・ページ不足");
        ok(Long.valueOf(123).equals(meta.getPersistentDataContainer().get(new org.bukkit.NamespacedKey("domcompany", "contract"), org.bukkit.persistence.PersistentDataType.LONG)), "契約番号のPDCが違う");
        var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        for (var page : meta.pages()) { String text = plain.serialize(page); ok(text.length() <= 256 && text.split("\n").length <= 14, "ページの文字・行が多すぎる"); }
        ok(meta.getAuthor().codePointCount(0, meta.getAuthor().length()) <= 16, "著者が長すぎる");
    }

    private void group() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        Company parent = found(a, CompanyType.CORPORATION, "TGP", now);
        sql("UPDATE " + st.companies + " SET level = 2, balance = 1000000 WHERE id = ?", parent.id());
        long pid = sv.group.requestCreate(a, "TGP", s.preset("小売業"), "TGC", "試験子会社", null, now);
        gov.executePending(pid, now + 2 * Settings.DAY);
        Company child = st.db.read(c -> st.companyByTag(c, "TGC"));
        ok(child != null, "子会社が作られていない");
        Company par = st.db.read(c -> sv.group.parentOf(c, child));
        ok(par != null && par.id() == parent.id(), "親会社として判定されない");
        ok(fails(() -> sv.group.requestCreate(a, "TGP", s.preset("小売業"), "TGD", "試験子会社2", null, now)), "Lv2 で2社目の子会社が作れた");
        ok(fails(() -> st.db.read(c -> {
            sv.group.checkAcquisition(c, child.id(), st.company(c, parent.id(), false), 10, now);
            return null;
        })), "子会社が親会社の株を持てた");
        UUID b = player(now);
        UUID d = player(now);
        Company x1 = found(b, CompanyType.CORPORATION, "TX1", now);
        Company x2 = found(d, CompanyType.CORPORATION, "TX2", now);
        st.db.tx(c -> {
            sv.stocks.addShares(c, x2.id(), Holder.player(d), -100);
            sv.stocks.addShares(c, x2.id(), x1.asHolder(), 100);
            return null;
        });
        ok(fails(() -> st.db.read(c -> {
            sv.group.checkAcquisition(c, x2.id(), st.company(c, x1.id(), false), 300, now);
            return null;
        })), "持ち合い 25% 超が通った");
    }

    private void inbox() throws Exception {
        long now = System.currentTimeMillis();
        UUID u = player(now);
        sv.ops.enqueue(List.of(new Payout(0, u, new BigDecimal("123"), false, "試験")), now);
        List<List<net.domcraft.domcompany.service.OpsService.Pending>> r = parallel(6, () -> sv.ops.claim(List.of(u), now));
        long got = r.stream().filter(l -> l != null).mapToLong(List::size).sum();
        ok(got == 1, "受け取り待ちを " + got + " 回取り出した");
        long id = r.stream().filter(l -> l != null && !l.isEmpty()).findFirst().get().get(0).id();
        sv.ops.unclaim(id);
        ok(sv.ops.claim(List.of(u), now).size() == 1, "戻したのに取り出せない");
    }

    private void onlineElsewhere() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        UUID t = player(now);
        found(a, CompanyType.CORPORATION, s.preset("金融業"), "TOE", now);
        long id = sv.finance.offerLoan(a, "TOE", name(t), new BigDecimal("10000"), BigDecimal.ZERO, 2, now);
        sv.finance.acceptLoan(t, false, id, now);
        sql("UPDATE " + st.players + " SET online_server = 'other-server' WHERE uuid = ?", t);
        ok(sv.finance.collectDue(now + 8 * Settings.DAY).isEmpty(), "別の台にいる人から返済を引こうとした");
        sql("UPDATE " + st.players + " SET online_server = NULL WHERE uuid = ?", t);
        ok(sv.finance.collectDue(now + 8 * Settings.DAY).size() == 1, "オフラインになったのに引かない");
    }

    private void cleanup() throws Exception {
        long now = System.currentTimeMillis();
        UUID u = player(now);
        long old = now - 400 * Settings.DAY;
        sql("INSERT INTO " + st.notices + " (uuid, company_id, at, text, read_at) VALUES (?, NULL, ?, '古い', ?)", u, old, old);
        sql("INSERT INTO " + st.prefix + "vault_log (company_id, page, at, uuid, action, item, amount) VALUES (999, 1, ?, ?, 'PUT', 'X', 1)", old, u);
        sql("INSERT INTO " + st.ledger + " (company_id, at, actor_uuid, kind, amount, balance_after, memo) VALUES (999, ?, NULL, 'ADMIN', 1, 1, '古い台帳')", old);
        sv.ops.cleanup(now);
        int n = st.db.read(c -> st.one(c, "SELECT COUNT(*) FROM " + st.notices + " WHERE text = '古い'", rs -> rs.getInt(1)));
        int v = st.db.read(c -> st.one(c, "SELECT COUNT(*) FROM " + st.prefix + "vault_log WHERE company_id = 999", rs -> rs.getInt(1)));
        int l = st.db.read(c -> st.one(c, "SELECT COUNT(*) FROM " + st.ledger + " WHERE company_id = 999", rs -> rs.getInt(1)));
        ok(n == 0 && v == 0 && l == 1, "通知 " + n + "・倉庫の記録 " + v + "・台帳 " + l);
    }

    private void alerts() throws Exception {
        long now = System.currentTimeMillis();
        long id = st.db.tx(c -> st.insert(c, "INSERT INTO " + st.adminLog + " (at, admin_uuid, target_company, target_uuid, action, reason)"
                + " VALUES (?, NULL, NULL, NULL, 'BANK_SHORT', '試験の通知')", now));
        List<List<net.domcraft.domcompany.service.OpsService.Alert>> r = parallel(6, () -> sv.ops.claimAlerts());
        long got = r.stream().filter(x -> x != null).flatMap(List::stream).filter(a -> a.id() == id).count();
        ok(got == 1, "同じ通知を " + got + " 回取り出した");
    }

    private void altsCheck() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        UUID b = player(now);
        Company co = found(a, CompanyType.CORPORATION, "TAL", now);
        join(co, a, b, now);
        sv.ops.joined(a, "10.0.0.7", now);
        sv.ops.joined(b, "10.0.0.7", now);
        ok(sv.ops.alts("TAL").size() > 1 && sv.ops.alts("TAL").get(1).contains("組 1"), "同じ IP の社員が出ない");
        if (s.stockEnabled) {
            sql("INSERT INTO " + st.prefix + "trades (company_id, at, price, qty, buyer, seller) VALUES (?, ?, 100, 10, ?, ?)",
                    co.id(), now, "P:" + b, "P:" + a);
            ok(sv.ops.washTrades("TAL", 30, now).size() > 1 && sv.ops.washTrades("TAL", 30, now).get(1).contains("取引所"),
                    "同じ IP どうしの売買が出ない");
        }
        String hash = st.db.read(c -> st.one(c, "SELECT ip_hash FROM " + st.players + " WHERE uuid = ?", rs -> rs.getString(1), a));
        ok(hash != null && hash.length() == 64 && !hash.contains("10.0.0.7"), "IP がハッシュになっていない");
    }

    private void industry() throws Exception {
        long now = System.currentTimeMillis();
        Industry retail = s.preset("小売業");
        Industry maker = s.preset("製造業");
        // 段ごとに倍・組み合わせは ×1.2（既定の値段）
        ok(eq(s.industryCost(retail), "90000") && eq(s.industryWeekly(retail), "1500"), "小売業の費用が 90000/1500 でない: "
                + s.industryCost(retail) + "/" + s.industryWeekly(retail));
        ok(eq(s.industryCost(maker), "96000") && eq(s.industryWeekly(maker), "1800"), "製造業の費用が 96000/1800 でない: "
                + s.industryCost(maker) + "/" + s.industryWeekly(maker));
        ok(eq(s.industryCost(Industry.plain("運送業")), "0"), "名前だけの業種に費用がかかった");
        UUID a = player(now);
        Company co = found(a, CompanyType.SOLE, Industry.plain("運送業"), "TIN", now);
        ok(s.shopRows(co.level(), co.industry()) == 27, "名前だけの業種のショップ枠が 27 でない");
        ok(fails(() -> companies.create(player(now), "x", CompanyType.SOLE, s.preset("金融業"), "TIX", "試験会社TIX", now)),
                "個人事業が銀行を持てた");
        sql("UPDATE " + st.companies + " SET balance = 200000 WHERE id = ?", co.id());
        Industry next = co.industry().with(Industry.Option.SHOP, 2);
        companies.changeIndustry(a, "TIN", next, new BigDecimal("90000"), now);
        Company after = company(co.id());
        ok(eq(after.balance(), "110000"), "差額 90000 が引かれていない: " + after.balance());
        ok(s.shopRows(after.level(), after.industry()) == 81, "ショップ枠が 81 でない");
        ok(eq(s.weeklyFee(after.level(), after.industry()), "3500"), "維持費が Lv1 2000 + 業種 1500 でない");
        // 30 日は変えられない
        ok(fails(() -> companies.changeIndustry(a, "TIN", next.named("運送業2"), BigDecimal.ZERO, now + 1000)), "30日以内に変えられた");
        // 期限後: 下げても返金なし。額が見せた額と違えば断る
        long later = now + s.industryCooldownMillis + 1000;
        ok(fails(() -> companies.changeIndustry(a, "TIN", next.with(Industry.Option.SHOP, 1), new BigDecimal("1"), later)),
                "見せた額と違う額で通った");
        companies.changeIndustry(a, "TIN", next.with(Industry.Option.SHOP, 1).with(Industry.Option.VAULT, 1), BigDecimal.ZERO, later);
        // 1段 30000 + 1段 30000 の ×1.2 = 72000 は、いまの 90000 より安いので差額 0
        ok(eq(company(co.id()).balance(), "110000"), "下げる変更でお金が動いた: " + company(co.id()).balance());
        // 倉庫の2ページ目に物があると下げられない
        st.db.tx(c -> {
            sv.vault.page(c, co.id(), 2, true);
            return null;
        });
        sql("UPDATE " + st.prefix + "vault_pages SET data = ? WHERE company_id = ? AND page = 2",
                net.domcraft.domcompany.storage.ItemCodec.encode(new ItemStack[] {new ItemStack(Material.DIRT, 1)}), co.id());
        long later2 = later + s.industryCooldownMillis + 1000;
        ok(fails(() -> companies.changeIndustry(a, "TIN", company(co.id()).industry().with(Industry.Option.VAULT, 0), BigDecimal.ZERO, later2)),
                "倉庫に物があるのに倉庫のページを減らせた");
    }

    private BigDecimal townQueued(long leaseId) throws Exception {
        BigDecimal t = st.db.read(c -> st.one(c, "SELECT COALESCE(SUM(amount), 0) FROM " + st.prefix + "town_payouts WHERE lease_id = ?",
                rs -> rs.getBigDecimal(1), leaseId));
        return t == null ? BigDecimal.ZERO : t;
    }

    private String leaseStatus(long id) throws Exception {
        return st.db.read(c -> st.one(c, "SELECT status FROM " + st.prefix + "leases WHERE id = ?", rs -> rs.getString(1), id));
    }

    private void land() throws Exception {
        long now = System.currentTimeMillis();
        long week = net.domcraft.domcompany.service.LandService.WEEK;
        net.domcraft.domcompany.service.LandService land = sv.land;
        UUID mayor = player(now);
        String town = UUID.randomUUID().toString();
        long l1 = land.offer(mayor, town, "試験町", "stw", 1, 1, new BigDecimal("1000"), now);
        ok(fails(() -> land.offer(mayor, town, "試験町", "stw", 1, 1, new BigDecimal("1000"), now)), "同じ区画を2回出せた");
        long l2 = land.offer(mayor, town, "試験町", "stw", 2, 1, new BigDecimal("1000"), now);
        long l3 = land.offer(mayor, town, "試験町", "stw", 3, 1, new BigDecimal("700"), now);
        UUID a = player(now);
        UUID e = player(now);
        Company co = found(a, CompanyType.SOLE, Industry.plain("倉庫業"), "TLD", now);
        join(co, a, e, now);
        sql("UPDATE " + st.companies + " SET balance = 1500 WHERE id = ?", co.id());
        ok(fails(() -> land.rent(e, "TLD", l1, now)), "平社員が借りられた");
        land.rent(a, "TLD", l1, now);
        ok(eq(company(co.id()).balance(), "500"), "1週目の地代が引かれていない: " + company(co.id()).balance());
        ok(eq(townQueued(l1), "900"), "町へ 9 割（900）が積まれていない: " + townQueued(l1));
        // Lv1 は1区画まで
        sql("UPDATE " + st.companies + " SET balance = 100000 WHERE id = ?", co.id());
        ok(fails(() -> land.rent(a, "TLD", l2, now)), "Lv1 で2区画目を借りられた");
        // 写し: 社員は入れる・部外者は入れない
        net.domcraft.domcompany.service.LandService.Snapshot snap = land.snapshot();
        net.domcraft.domcompany.service.LandService.View v = snap.at("stw", 1, 1);
        ok(v != null && v.companyId() == co.id() && snap.member(co.id(), e) && !snap.member(co.id(), mayor), "写しが正しくない");
        net.domcraft.domcompany.service.LandService.View offered = snap.at("stw", 2, 1);
        ok(offered != null && "OFFERED".equals(offered.status()) && offered.companyId() == 0,
                "募集中の区画の写しが違う（町長の操作を止めるために入れる）");
        // 1週後: 2週目を引く
        land.sweep(now + week + 1);
        ok(eq(company(co.id()).balance(), "99000") && eq(townQueued(l1), "1800"), "2週目が引かれていない: " + company(co.id()).balance());
        // 町への入金を拾う → 終える
        List<net.domcraft.domcompany.service.LandService.TownPayout> ps = land.claimTownPayouts("s1", now);
        ok(ps.size() == 2, "町への入金が 2 件でない: " + ps.size());
        ok(land.claimTownPayouts("s2", now).isEmpty(), "拾った入金を別の台も拾えた");
        for (net.domcraft.domcompany.service.LandService.TownPayout p : ps) {
            land.finishTownPayout(p, "OK", now);
        }
        // 払えない: 1回目は猶予、2回目で引き上げ期間
        sql("UPDATE " + st.companies + " SET balance = 0 WHERE id = ?", co.id());
        land.sweep(now + 2 * week + 1);
        ok("ACTIVE".equals(leaseStatus(l1)), "1回の未払いで終わった");
        land.sweep(now + 2 * week + 2);
        ok("ACTIVE".equals(leaseStatus(l1)), "引き落としの再試行が早すぎる");
        land.sweep(now + 2 * week + s.landRetryMillis + 2);
        ok("GRACE".equals(leaseStatus(l1)), "続けて払えないのに引き上げ期間にならない: " + leaseStatus(l1));
        ok(land.snapshot().at("stw", 1, 1) != null, "引き上げ期間に区画を守っていない");
        land.sweep(now + 2 * week + s.landRetryMillis + s.landGraceMillis + 3);
        ok("ENDED".equals(leaseStatus(l1)) && land.snapshot().at("stw", 1, 1) == null, "引き上げ期間のあとに終わらない");
        // 終わった区画はまた出せる
        land.offer(mayor, town, "試験町", "stw", 1, 1, new BigDecimal("1000"), now);
        // 予告: 最後の週は日割り
        sql("UPDATE " + st.companies + " SET balance = 100000 WHERE id = ?", co.id());
        land.rent(a, "TLD", l3, now);
        ok(eq(company(co.id()).balance(), "99300"), "l3 の1週目が引かれていない");
        land.noticeByTown(town, l3, now + 3 * 86_400_000L);
        ok(fails(() -> land.noticeByTown(UUID.randomUUID().toString(), l2, now)), "よその町が予告できた");
        land.sweep(now + week + 1);
        // 予告の終わり = 3日 + 14日 = 17日。2週目（7〜14日）は全額、3週目は 14〜17日の 3/7
        ok(eq(company(co.id()).balance(), "98600"), "予告後の2週目が全額でない: " + company(co.id()).balance());
        land.sweep(now + 2 * week + 1);
        ok(eq(company(co.id()).balance(), "98300"), "最後の週が日割り（300）でない: " + company(co.id()).balance());
        land.sweep(now + 17 * 86_400_000L + 1);
        ok("ENDED".equals(leaseStatus(l3)), "予告の期限で終わらない: " + leaseStatus(l3));
        // 会社からの解約: 前払いの終わりまで
        land.rent(a, "TLD", l2, now);
        land.cancelByCompany(a, "TLD", l2, now + 86_400_000L);
        ok("ENDING".equals(leaseStatus(l2)), "解約が ENDING にならない");
        BigDecimal before = company(co.id()).balance();
        land.sweep(now + week - 1);
        ok("ENDING".equals(leaseStatus(l2)) && company(co.id()).balance().compareTo(before) == 0, "解約後に地代が引かれた");
        land.sweep(now + week + 1);
        ok("ENDED".equals(leaseStatus(l2)), "前払いの終わりで終わらない");
        // 町の消滅: 引き上げ期間へ・出しただけのものは下げる
        long l4 = land.offer(mayor, town, "試験町", "stw", 4, 1, new BigDecimal("500"), now);
        long l5 = land.offer(mayor, town, "試験町", "stw", 5, 1, new BigDecimal("500"), now);
        land.rent(a, "TLD", l4, now);
        land.onTownGone(town, now);
        ok("GRACE".equals(leaseStatus(l4)) && "WITHDRAWN".equals(leaseStatus(l5)), "町の消滅の扱いが違う: " + leaseStatus(l4) + "/" + leaseStatus(l5));
    }

    private void vaultLock() throws Exception {
        long now = System.currentTimeMillis();
        UUID a = player(now);
        UUID e = player(now);
        Company co = found(a, CompanyType.SOLE, "TVL", now);
        join(co, a, e, now);
        net.domcraft.domcompany.service.VaultService.Opened o = sv.vault.open(a, "TVL", 1, "s1", now);
        ok(fails(() -> sv.vault.open(e, "TVL", 1, "s2", now)), "2人目が開けた");
        net.domcraft.domcompany.service.VaultService.Opened o2 = sv.vault.open(e, "TVL", 1, "s2", now + s.vaultLockMillis + 1);
        ok(o2.canPut() && !o2.canTake(), "平社員の権限が既定（入れる○・出す×）でない");
        ok(fails(() -> sv.vault.save(co.id(), 1, a, o.token(), null, o.rev(), List.of(), true, now)), "ロックを失った人の保存が通った");
        // 同じ人が同じページを2枚開けない（台が違っても）
        ok(fails(() -> sv.vault.open(e, "TVL", 1, "s1", now + s.vaultLockMillis + 2)), "同じ人が同じページを2枚開けた");
        // 古い画面の解放・延長が、新しいロックに触らない
        sv.vault.release(co.id(), 1, o.token());
        ok(!sv.vault.heartbeat(co.id(), 1, a, o.token(), false, false, true, now + s.vaultLockMillis + 2), "古い画面でロックを延ばせた");
        ok(fails(() -> sv.vault.open(a, "TVL", 1, "s1", now + s.vaultLockMillis + 2)), "古い画面の解放で他人のロックが消えた");
        ok(sv.vault.heartbeat(co.id(), 1, e, o2.token(), false, true, false, now + s.vaultLockMillis + 2), "今の画面でロックを延ばせない");
        sv.vault.release(co.id(), 1, o2.token());
    }
}
