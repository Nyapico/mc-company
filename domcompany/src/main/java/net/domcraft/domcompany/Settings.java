package net.domcraft.domcompany;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import net.domcraft.domcompany.model.Industry;
import net.domcraft.domcompany.model.Rank;
import org.bukkit.configuration.file.FileConfiguration;

/** config.yml を型つきで読んだもの。reload のたびに作り直す。 */
public final class Settings {

    public record Level(int level, BigDecimal cost, int minMembers, int minDays, int memberCap, BigDecimal weeklyFee,
                        int vaultPages, int buybackRows, int shopRows, int subsidiaries, int leases) {
    }

    /** 業種の項目1つの値段。段 k（1から）の費用は cost × 2^(k-1)、週の維持費も同じく倍々。 */
    public record IndustryPrice(int max, BigDecimal cost, BigDecimal weekly) {
    }

    public static final long HOUR = 3_600_000L;
    public static final long DAY = 24 * HOUR;

    public final String serverName;
    public final int sweepMinutes;
    public final int maxCompanies;
    public final int viceMax;
    public final Rank joinRank;
    public final BigDecimal reserveRatio;
    public final BigDecimal largeWithdrawRatio;
    public final long pendingMillis;
    public final long inviteMillis;
    public final BigDecimal soleCost;
    public final BigDecimal soleCapital;
    public final BigDecimal corpCost;
    public final BigDecimal corpCapital;
    public final BigDecimal toCorpCost;
    public final BigDecimal toCorpCapitalAdd;
    public final long industryCooldownMillis;
    /** 業種の項目ごとの値段と上限。 */
    public final Map<Industry.Option, IndustryPrice> industryPrices;
    /** 2種類以上を組み合わせたときの割増（種類が1つ増えるごとに合計へ足す割合）。 */
    public final BigDecimal industryComboSurcharge;
    /** 買取表の1段で増える行数。 */
    public final int buybackRowsPerStep;
    /** ひな形（名前 → 構成）。設立と業種の変更で選べる。 */
    public final Map<String, Industry> industryPresets;

    // 会社の土地（Main の Towny の区画を町が会社に貸す）
    /** 地代のうち消える割合（残りが町の口座へ）。 */
    public final BigDecimal landFeeRate;
    /** 町から解約するときの予告。 */
    public final long landNoticeMillis;
    /** 契約が終わったあと（滞納・町の消滅）、会社が荷物を引き上げられる期間。 */
    public final long landGraceMillis;
    /** 地代を続けてこの回数払えないと契約が終わる。 */
    public final int landUnpaidLimit;
    /** 払えなかったときに次に引き落としを試すまでの間。 */
    public final long landRetryMillis;
    public final BigDecimal landMinRent;
    public final long actingMillis;
    public final long transferMillis;
    public final long feeIntervalMillis;
    public final int dormantAfter;
    public final int liquidateAfter;
    public final List<Level> levels;
    public final Pattern namePattern;
    public final Pattern tagPattern;
    public final List<String> ngWords;
    public final ZoneId zone;

    // 第2段
    public final long vaultLockMillis;
    public final int chatRetentionHours;
    public final int defaultMinPlayMinutes;
    public final int hiringBlockAfterUnpaid;

    // 第3段（株・総会・親子会社）
    public final boolean stockEnabled;
    public final long initialShares;
    public final int authorizedMultiplier;
    public final long meetingMillis;
    public final BigDecimal meetingMinTurnout;
    public final BigDecimal specialResolution;
    public final BigDecimal proposalThreshold;
    public final BigDecimal discountIssueLine;
    public final long offerMillis;
    public final BigDecimal crossHoldingMax;
    public final int maxGroupDepth;

    // 第4段（取引所・金融）
    public final BigDecimal marketFeeRate;
    public final BigDecimal priceBand;
    public final BigDecimal tobThreshold;
    public final BigDecimal largeHoldingLine;
    public final int listingMinLevel;
    public final int listingMinMembers;
    public final long delistGraceMillis;
    public final BigDecimal depositRateMax;
    public final BigDecimal loanRateMax;
    public final int loanMaxWeeks;
    public final BigDecimal interestOnlyRateMaxPerDay;
    public final int loanIntervalDaysMin, loanIntervalDaysMax, contractMailDays, requestMaxOpen;
    public final long requestMillis;
    public final int loanDefaultAfter;
    public final long interestIntervalMillis;
    public final long reportIntervalMillis;

    // 運用（掃除・通知・AFK）
    public final long keepReadNotices;
    public final long keepUnreadNotices;
    public final long keepVaultLog;
    public final long keepPayslips;
    public final long keepTrades;
    public final long keepActivity;
    public final long keepClosed;
    public final String alertWebhook;
    public final List<String> alertActions;
    public final int afkMinutes;

    public Settings(FileConfiguration c) {
        serverName = c.getString("server-name", "unknown");
        sweepMinutes = Math.max(1, c.getInt("sweep-interval-minutes", 10));
        maxCompanies = Math.max(1, c.getInt("max-companies-per-player", 3));
        viceMax = Math.max(0, c.getInt("vice-max", 2));
        Rank jr = Rank.parse(c.getString("join-rank", "EMPLOYEE"));
        joinRank = jr == null || jr.isOfficer() ? Rank.EMPLOYEE : jr;
        reserveRatio = money(c, "reserve-ratio", "0.5");
        largeWithdrawRatio = money(c, "large-withdraw-ratio", "0.3");
        pendingMillis = (long) (c.getDouble("pending-hours", 24) * HOUR);
        inviteMillis = (long) (c.getDouble("invite-expire-hours", 48) * HOUR);
        soleCost = money(c, "found.sole.cost", "100000");
        soleCapital = money(c, "found.sole.capital", "50000");
        corpCost = money(c, "found.corp.cost", "500000");
        corpCapital = money(c, "found.corp.capital", "300000");
        toCorpCost = money(c, "type-change-to-corp.cost", "400000");
        toCorpCapitalAdd = money(c, "type-change-to-corp.capital-add", "250000");
        industryCooldownMillis = (long) (c.getDouble("industry.cooldown-days", c.getDouble("industry-change-cooldown-days", 30)) * DAY);
        industryPrices = readIndustryPrices(c);
        industryComboSurcharge = money(c, "industry.combo-surcharge", "0.2");
        buybackRowsPerStep = Math.max(1, c.getInt("industry.options.buyback.rows-per-step", 3));
        industryPresets = readPresets(c, industryPrices);
        landFeeRate = money(c, "land.fee-rate", "0.1");
        landNoticeMillis = (long) (c.getDouble("land.town-notice-days", 14) * DAY);
        landGraceMillis = (long) (c.getDouble("land.grace-days", 7) * DAY);
        landUnpaidLimit = Math.max(1, c.getInt("land.unpaid-limit", 2));
        landRetryMillis = (long) (c.getDouble("land.retry-hours", 24) * HOUR);
        landMinRent = money(c, "land.min-rent", "100");
        actingMillis = (long) (c.getDouble("absent-acting-days", 14) * DAY);
        transferMillis = (long) (c.getDouble("absent-transfer-days", 30) * DAY);
        feeIntervalMillis = (long) (c.getDouble("fee-interval-days", 7) * DAY);
        dormantAfter = Math.max(1, c.getInt("dormant-after", 3));
        liquidateAfter = Math.max(dormantAfter, c.getInt("liquidate-after", 6));
        levels = readLevels(c);
        namePattern = Pattern.compile(c.getString("name-regex", "^.{2,16}$"));
        tagPattern = Pattern.compile(c.getString("tag-regex", "^[A-Z0-9]{2,5}$"));
        List<String> ng = new ArrayList<>();
        for (String w : c.getStringList("ng-words")) {
            if (w != null && !w.isBlank()) {
                ng.add(w.toLowerCase(Locale.ROOT));
            }
        }
        ngWords = List.copyOf(ng);
        ZoneId z;
        try {
            z = ZoneId.of(c.getString("database.serverTimezone", "Asia/Tokyo"));
        } catch (Exception e) {
            z = ZoneId.of("Asia/Tokyo");
        }
        zone = z;

        vaultLockMillis = (long) (c.getDouble("vault.lock-seconds", 60) * 1000);
        chatRetentionHours = Math.max(1, c.getInt("chat.retention-hours", 24));
        defaultMinPlayMinutes = Math.max(0, c.getInt("payroll.default-min-play-minutes", 60));
        hiringBlockAfterUnpaid = Math.max(1, c.getInt("payroll.hiring-block-after-unpaid", 3));

        stockEnabled = c.getBoolean("features.stock", false);
        initialShares = Math.max(1, c.getLong("stock.initial-shares", 1000));
        authorizedMultiplier = Math.max(1, c.getInt("stock.authorized-multiplier", 4));
        meetingMillis = (long) (c.getDouble("stock.meeting-hours", 48) * HOUR);
        meetingMinTurnout = money(c, "stock.meeting-min-turnout", "0.3334");
        specialResolution = money(c, "stock.special-resolution", "0.6667");
        proposalThreshold = money(c, "stock.proposal-threshold", "0.03");
        discountIssueLine = money(c, "stock.discount-issue-line", "0.9");
        offerMillis = (long) (c.getDouble("stock.offer-hours", 48) * HOUR);
        crossHoldingMax = money(c, "stock.cross-holding-max", "0.25");
        maxGroupDepth = Math.max(1, c.getInt("stock.max-group-depth", 3));

        marketFeeRate = money(c, "market.fee-rate", "0.01");
        priceBand = money(c, "market.price-band", "0.3");
        tobThreshold = money(c, "market.tob-threshold", "0.3334");
        largeHoldingLine = money(c, "market.large-holding", "0.05");
        listingMinLevel = c.getInt("market.listing-min-level", 3);
        listingMinMembers = c.getInt("market.listing-min-members", 5);
        delistGraceMillis = (long) (c.getDouble("market.delist-grace-days", 14) * DAY);
        depositRateMax = money(c, "finance.deposit-rate-max", "2");
        loanRateMax = money(c, "finance.loan-rate-max", "5");
        interestOnlyRateMaxPerDay = money(c, "finance.interest-only-rate-max-per-day", "5");
        loanIntervalDaysMin = Math.max(1, c.getInt("finance.loan-interval-days-min", 1));
        loanIntervalDaysMax = Math.max(loanIntervalDaysMin, c.getInt("finance.loan-interval-days-max", 30));
        contractMailDays = Math.max(1, c.getInt("finance.contract-mail-days", 30));
        requestMaxOpen = Math.max(1, c.getInt("finance.request-max-open", 3));
        requestMillis = Math.max(1, c.getInt("finance.request-days", 7)) * DAY;
        loanMaxWeeks = Math.max(1, c.getInt("finance.loan-max-weeks", 52));
        loanDefaultAfter = Math.max(1, c.getInt("finance.loan-default-after", 3));
        interestIntervalMillis = (long) (c.getDouble("finance.interest-interval-days", 7) * DAY);
        reportIntervalMillis = (long) (c.getDouble("report.interval-days", 7) * DAY);
        keepReadNotices = (long) (c.getDouble("retention.read-notices-days", 30) * DAY);
        keepUnreadNotices = (long) (c.getDouble("retention.unread-notices-days", 90) * DAY);
        keepVaultLog = (long) (c.getDouble("retention.vault-log-days", 180) * DAY);
        keepPayslips = (long) (c.getDouble("retention.payslips-days", 365) * DAY);
        keepTrades = (long) (c.getDouble("retention.trades-days", 180) * DAY);
        keepActivity = (long) (c.getDouble("retention.activity-days", 120) * DAY);
        keepClosed = (long) (c.getDouble("retention.closed-days", 90) * DAY);
        alertWebhook = c.getString("alerts.discord-webhook", "").trim();
        List<String> acts = c.getStringList("alerts.actions");
        alertActions = acts.isEmpty() ? List.of("MERGER_NOTICE", "RETAIL_DOMINANCE", "BANK_SHORT", "DEPOSIT_LOSS", "INTEREST_UNPAID",
                "LOAN_DEFAULT", "LISTING_APPLY", "PAYOUT_FAILED", "PAYROLL_UNPAID", "VAULT_SAVE_FAILED", "COLLECTION_UNKNOWN", "LAND_PAYOUT_FAILED",
                "WARN", "SUSPEND", "RENAME", "DISSOLVE", "FINE", "BAN_OFFICER", "BLOCK", "DELIST", "FORCE_SELL")
                : List.copyOf(acts);
        afkMinutes = Math.max(1, c.getInt("payroll.afk-minutes", 5));
    }

    /** 業種の段込みの倉庫ページ数。 */
    public int vaultPages(int level, Industry industry) {
        return level(level).vaultPages() + industry.vault();
    }

    /** 業種の段込みの買取表の行数。 */
    public int buybackRows(int level, Industry industry) {
        return level(level).buybackRows() + industry.buyback() * buybackRowsPerStep;
    }

    /** 業種の段込みのショップの商品数（1段 = 27）。 */
    public int shopRows(int level, Industry industry) {
        return level(level).shopRows() + industry.shop() * 27;
    }

    /** 業種の段込みの、借りられる区画の数。 */
    public int maxLeases(int level, Industry industry) {
        return level(level).leases() + industry.lease();
    }

    /** 週の維持費（会社レベルの分 + 業種の分）。 */
    public BigDecimal weeklyFee(int level, Industry industry) {
        return level(level).weeklyFee().add(industryWeekly(industry));
    }

    /** 業種の初期費用の合計（0 段からその構成にするまで）。 */
    public BigDecimal industryCost(Industry industry) {
        return industrySum(industry, false);
    }

    /** 業種の週の維持費。 */
    public BigDecimal industryWeekly(Industry industry) {
        return industrySum(industry, true);
    }

    private BigDecimal industrySum(Industry industry, boolean weekly) {
        BigDecimal sum = BigDecimal.ZERO;
        for (Industry.Option o : Industry.Option.values()) {
            IndustryPrice pr = industryPrices.get(o);
            int lv = industry.level(o);
            if (pr == null || lv <= 0) {
                continue;
            }
            // 1段目 base、2段目 base×2 … の合計 = base × (2^lv − 1)
            BigDecimal unit = weekly ? pr.weekly() : pr.cost();
            sum = sum.add(unit.multiply(BigDecimal.valueOf((1L << Math.min(lv, 30)) - 1)));
        }
        int kinds = industry.kinds();
        if (kinds > 1) {
            sum = sum.multiply(BigDecimal.ONE.add(industryComboSurcharge.multiply(BigDecimal.valueOf(kinds - 1))));
        }
        return sum.setScale(0, java.math.RoundingMode.HALF_UP);
    }

    /** 段の上限。 */
    public int industryMax(Industry.Option o) {
        IndustryPrice pr = industryPrices.get(o);
        return pr == null ? 0 : pr.max();
    }

    /** ひな形を名前で探す（「小売」「小売業」どちらでも）。無ければ null。 */
    public Industry preset(String name) {
        if (name == null) {
            return null;
        }
        String t = name.trim();
        for (Map.Entry<String, Industry> e : industryPresets.entrySet()) {
            String k = e.getKey();
            if (k.equals(t) || (k.endsWith("業") && k.substring(0, k.length() - 1).equals(t))) {
                return e.getValue();
            }
        }
        return null;
    }

    private static Map<Industry.Option, IndustryPrice> readIndustryPrices(FileConfiguration c) {
        Map<Industry.Option, IndustryPrice> out = new java.util.EnumMap<>(Industry.Option.class);
        // 既定値（同梱の config と同じ）
        Object[][] defs = {
                {Industry.Option.SHOP, 8, "30000", "500"},
                {Industry.Option.VAULT, 5, "30000", "500"},
                {Industry.Option.BUYBACK, 5, "50000", "1000"},
                {Industry.Option.LEASE, 4, "30000", "500"},
                {Industry.Option.BANK, 1, "200000", "3000"},
        };
        for (Object[] d : defs) {
            Industry.Option o = (Industry.Option) d[0];
            String path = "industry.options." + o.key();
            int max = Math.max(0, c.getInt(path + ".max", (Integer) d[1]));
            if (o == Industry.Option.BANK) {
                max = Math.min(1, max);
            }
            out.put(o, new IndustryPrice(max, money(c, path + ".cost", (String) d[2]), money(c, path + ".weekly", (String) d[3])));
        }
        return out;
    }

    private static Map<String, Industry> readPresets(FileConfiguration c, Map<Industry.Option, IndustryPrice> prices) {
        Map<String, Industry> out = new java.util.LinkedHashMap<>();
        org.bukkit.configuration.ConfigurationSection sec = c.getConfigurationSection("industry.presets");
        if (sec == null) {
            out.put("小売業", new Industry("小売業", 2, 0, 0, 0, false));
            out.put("製造業", new Industry("製造業", 0, 1, 1, 0, false));
            out.put("金融業", new Industry("金融業", 0, 0, 0, 0, true));
            return out;
        }
        for (String name : sec.getKeys(false)) {
            Industry i = Industry.plain(name);
            for (Industry.Option o : Industry.Option.values()) {
                int lv = sec.getInt(name + "." + o.key(), 0);
                IndustryPrice pr = prices.get(o);
                i = i.with(o, Math.max(0, Math.min(pr == null ? 0 : pr.max(), lv)));
            }
            out.put(name, i);
        }
        return out;
    }

    public Level level(int level) {
        for (Level l : levels) {
            if (l.level() == level) {
                return l;
            }
        }
        return levels.get(levels.size() - 1);
    }

    /** 次のレベル。最大なら null。 */
    public Level nextLevel(int level) {
        for (Level l : levels) {
            if (l.level() == level + 1) {
                return l;
            }
        }
        return null;
    }

    public boolean containsNgWord(String text) {
        String t = text.toLowerCase(Locale.ROOT);
        for (String w : ngWords) {
            if (t.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private static BigDecimal money(FileConfiguration c, String path, String def) {
        try {
            return new BigDecimal(String.valueOf(c.get(path, def)).trim());
        } catch (NumberFormatException e) {
            return new BigDecimal(def);
        }
    }

    // 第2段以降で足したレベルごとの値。古い config に書いていなくても、同梱の config と同じ値になるように
    private static final int[] DEF_VAULT = {1, 2, 3, 4, 6};
    private static final int[] DEF_BUYBACK = {3, 5, 8, 12, 16};
    private static final int[] DEF_SHOP = {27, 36, 45, 54, 63};
    private static final int[] DEF_SUBS = {0, 1, 2, 3, 5};
    private static final int[] DEF_LEASES = {1, 2, 3, 5, 8};

    private static int def(int[] table, int level) {
        return table[Math.max(0, Math.min(table.length - 1, level - 1))];
    }

    private static List<Level> readLevels(FileConfiguration c) {
        List<Level> out = new ArrayList<>();
        for (Map<?, ?> m : c.getMapList("levels")) {
            try {
                int lv = num(m, "level", 1).intValue();
                out.add(new Level(
                        lv,
                        new BigDecimal(String.valueOf(m.containsKey("cost") ? m.get("cost") : 0)),
                        num(m, "min-members", 1).intValue(),
                        num(m, "min-days", 0).intValue(),
                        num(m, "member-cap", 5).intValue(),
                        new BigDecimal(String.valueOf(m.containsKey("weekly-fee") ? m.get("weekly-fee") : 0)),
                        num(m, "vault-pages", def(DEF_VAULT, lv)).intValue(),
                        num(m, "buyback-rows", def(DEF_BUYBACK, lv)).intValue(),
                        num(m, "shop-rows", def(DEF_SHOP, lv)).intValue(),
                        num(m, "subsidiaries", def(DEF_SUBS, lv)).intValue(),
                        num(m, "leases", def(DEF_LEASES, lv)).intValue()));
            } catch (RuntimeException ignored) {
                // 壊れた行は飛ばす
            }
        }
        if (out.isEmpty()) {
            out.add(new Level(1, BigDecimal.ZERO, 1, 0, 5, new BigDecimal("2000"), 1, 3, 27, 0, 1));
        }
        out.sort(Comparator.comparingInt(Level::level));
        return List.copyOf(out);
    }

    private static Number num(Map<?, ?> m, String key, int def) {
        Object v = m.get(key);
        if (v instanceof Number n) {
            return n;
        }
        try {
            return v == null ? def : Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
