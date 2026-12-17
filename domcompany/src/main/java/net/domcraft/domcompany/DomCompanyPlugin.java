package net.domcraft.domcompany;

import java.sql.SQLException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import net.domcraft.domcompany.service.DebtService;
import net.domcraft.domcompany.integration.MailboxBridge;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;
import net.domcraft.domcompany.command.CompanyAdminCommand;
import net.domcraft.domcompany.command.CompanyCommand;
import net.domcraft.domcompany.economy.VaultEconomy;
import net.domcraft.domcompany.listener.PresenceListener;
import net.domcraft.domcompany.command.SideCommands;
import net.domcraft.domcompany.menu.CompanyMenu;
import net.domcraft.domcompany.menu.DeliverMenu;
import net.domcraft.domcompany.menu.ShopMenu;
import net.domcraft.domcompany.menu.VaultMenu;
import net.domcraft.domcompany.command.MarketCommands;
import net.domcraft.domcompany.service.OpsService;
import net.domcraft.domcompany.command.StockCommands;
import net.domcraft.domcompany.service.FinanceService;
import net.domcraft.domcompany.service.MarketService;
import net.domcraft.domcompany.service.BuybackService;
import net.domcraft.domcompany.service.GroupService;
import net.domcraft.domcompany.service.MeetingService;
import net.domcraft.domcompany.service.StockService;
import net.domcraft.domcompany.service.ChatService;
import net.domcraft.domcompany.service.PayrollService;
import net.domcraft.domcompany.service.ShopService;
import net.domcraft.domcompany.service.VaultService;
import net.domcraft.domcompany.papi.CompanyCache;
import net.domcraft.domcompany.papi.CompanyExpansion;
import net.domcraft.domcompany.service.AdminService;
import net.domcraft.domcompany.service.BankService;
import net.domcraft.domcompany.service.CompanyException;
import net.domcraft.domcompany.service.CompanyService;
import net.domcraft.domcompany.service.GovernanceService;
import net.domcraft.domcompany.service.GovernanceService.Payout;
import net.domcraft.domcompany.service.Money;
import net.domcraft.domcompany.storage.CompanyStorage;
import net.domcraft.domcompany.storage.Database;
import net.domcraft.domcompany.task.Sweeper;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * 会社システム。正本は共有 MySQL で、各台はプレースホルダ用の写し以外を持たない。
 *
 * <p>スレッドの決まり: DB は非同期スレッド、Vault とプレイヤーへの表示はメインスレッド。
 * {@link #async} がその往復をまとめる。
 */
public final class DomCompanyPlugin extends JavaPlugin {

    public static final String PREFIX = "§6[会社] §f";

    @FunctionalInterface
    public interface DbTask<T> {
        T run() throws Exception;
    }

    @FunctionalInterface
    public interface DbRunnable {
        void run() throws Exception;
    }

    private Settings settings;
    private Database database;
    private CompanyStorage storage;
    private GovernanceService governance;
    private CompanyService companies;
    private BankService bank;
    private AdminService admin;
    private Sweeper sweeper;
    private CompanyCache cache;
    private CompanyMenu menu;
    private VaultEconomy economy;
    private VaultService vault;
    private BuybackService buyback;
    private ShopService shop;
    private PayrollService payroll;
    private ChatService chat;
    private StockService stocks;
    private GroupService group;
    private MeetingService meetings;
    private MarketService market;
    private FinanceService finance;
    private net.domcraft.domcompany.service.LandService land;
    /** Towny がある台でだけ入る（会社の土地の守りと町への入金）。 */
    private net.domcraft.domcompany.service.LandWorld landWorld;
    private OpsService ops;
    private VaultMenu vaultMenu;
    private DeliverMenu deliverMenu;
    private ShopMenu shopMenu;
    private net.domcraft.domcompany.menu.IndustryMenu industryMenu;
    private CompanyCommand companyCommand;
    private final List<BukkitTask> tasks = new ArrayList<>();
    private int presenceTick;
    private volatile long chatCursor = -1;
    private volatile boolean chatPolling;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        economy = new VaultEconomy(this);
        if (!economy.isReady()) {
            getLogger().severe("Vault の経済が見つかりません。DomCompany を止めます。");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        try {
            build();
        } catch (SQLException e) {
            getLogger().log(Level.SEVERE, "DB に接続できません。DomCompany を止めます。", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        menu = new CompanyMenu(this);
        vaultMenu = new VaultMenu(this);
        deliverMenu = new DeliverMenu(this);
        shopMenu = new ShopMenu(this);
        industryMenu = new net.domcraft.domcompany.menu.IndustryMenu(this);
        getServer().getPluginManager().registerEvents(new PresenceListener(this), this);
        getServer().getPluginManager().registerEvents(menu, this);
        getServer().getPluginManager().registerEvents(vaultMenu, this);
        getServer().getPluginManager().registerEvents(deliverMenu, this);
        getServer().getPluginManager().registerEvents(shopMenu, this);
        getServer().getPluginManager().registerEvents(industryMenu, this);
        CompanyCommand cmd = new CompanyCommand(this);
        companyCommand = cmd;
        cmd.addHandler(new StockCommands(this));
        cmd.addHandler(new MarketCommands(this));
        cmd.addHandler(new net.domcraft.domcompany.command.LandCommands(this));
        if (getServer().getPluginManager().getPlugin("Towny") != null) {
            try {
                landWorld = (net.domcraft.domcompany.service.LandWorld) Class.forName("net.domcraft.domcompany.towny.TownyLand")
                        .getConstructor(DomCompanyPlugin.class).newInstance(this);
                getServer().getPluginManager().registerEvents((org.bukkit.event.Listener) landWorld, this);
                // 起動直後から守る（最初の読み直しを待つと、その間は借りられた区画が無防備になる）
                refreshLand();
                getLogger().info("Towny と連携しました（会社の土地を扱えます）。");
            } catch (ReflectiveOperationException | LinkageError e) {
                getLogger().log(Level.WARNING, "Towny と連携できませんでした。会社の土地は使えません", e);
            }
        }
        SideCommands side = new SideCommands(this);
        for (String name : List.of("cc", "shop")) {
            PluginCommand pc = getCommand(name);
            if (pc != null) {
                pc.setExecutor(side);
                pc.setTabCompleter(side);
            }
        }
        PluginCommand company = getCommand("company");
        if (company != null) {
            company.setExecutor(cmd);
            company.setTabCompleter(cmd);
        }
        CompanyAdminCommand adminCmd = new CompanyAdminCommand(this);
        PluginCommand companyAdmin = getCommand("companyadmin");
        if (companyAdmin != null) {
            companyAdmin.setExecutor(adminCmd);
            companyAdmin.setTabCompleter(adminCmd);
        }
        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            new CompanyExpansion(cache, getPluginMeta().getVersion()).register();
            getLogger().info("PlaceholderAPI に %domcompany_*% を登録しました。");
        }
        startTasks();
        // 前回落ちたときに「この台にいる」まま残った印を消す
        runAsync(() -> ops.resetServer());
        getLogger().info("DomCompany を有効にしました（台: " + settings.serverName + "）。");
    }

    @Override
    public void onDisable() {
        stopTasks();
        if (vaultMenu != null) {
            vaultMenu.shutdown();
        }
        if (database != null) {
            database.close();
        }
    }

    /** 設定を読み直して DB と各サービスを作り直す。 */
    private void build() throws SQLException {
        reloadConfig();
        Settings s = new Settings(getConfig());
        Database db = new Database(getConfig().getConfigurationSection("database") == null
                ? getConfig().createSection("database") : getConfig().getConfigurationSection("database"), getLogger());
        CompanyStorage st = new CompanyStorage(db, getConfig().getString("database.table-prefix", "domcompany_"));
        st.init();
        Database old = database;
        settings = s;
        database = db;
        storage = st;
        Services sv = new Services(s, st, getLogger());
        governance = sv.governance;
        companies = sv.companies;
        bank = sv.bank;
        admin = sv.admin;
        sweeper = sv.sweeper;
        vault = sv.vault;
        buyback = sv.buyback;
        shop = sv.shop;
        payroll = sv.payroll;
        chat = sv.chat;
        stocks = sv.stocks;
        group = sv.group;
        meetings = sv.meetings;
        market = sv.market;
        finance = sv.finance;
        finance.setMailbox(new MailboxBridge());
        land = sv.land;
        ops = sv.ops;
        sweepTasks.clear();
        sweepTasks.addAll(sv.sweepTasks);
        if (cache == null) {
            cache = new CompanyCache(st);
        } else {
            cache.use(st);
        }
        if (old != null) {
            old.close();
        }
    }

    public void reloadAll() throws SQLException {
        stopTasks();
        build();
        startTasks();
    }

    private void startTasks() {
        long sweepTicks = settings.sweepMinutes * 60L * 20L;
        tasks.add(Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::sweep, 20L * 60, sweepTicks));
        // 20秒ごと: 通知の配達。5分ごと: 最終ログインの更新とプレースホルダの読み直し
        tasks.add(Bukkit.getScheduler().runTaskTimer(this, () -> {
            deliverNotices();
            vaultMenu.tick();
            if (++presenceTick % 15 == 0) {
                List<UUID> online = onlineUuids();
                // 放置（afk-minutes 以上操作なし）の人はプレイ時間に数えない
                List<UUID> active = new ArrayList<>();
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (p.getIdleDuration().toMinutes() < settings.afkMinutes) {
                        active.add(p.getUniqueId());
                    }
                }
                runAsync(() -> {
                    long now = System.currentTimeMillis();
                    storage.db.tx(c -> {
                        storage.touch(c, online, now);
                        return null;
                    });
                    payroll.addActivity(active, 5, now);
                    cache.refresh(online);
                });
            }
        }, 20L * 20, 20L * 20));
        // 30秒ごと: 運営への通知（Discord）
        if (!settings.alertWebhook.isEmpty()) {
            tasks.add(Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::sendAlerts, 20L * 40, 20L * 30));
        }
        // 会社の土地（Towny のある台だけ）: 30秒ごとに区画の写しを読み直し、60秒ごとに町への地代を入れる
        if (landWorld != null) {
            tasks.add(Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::refreshLand, 20L * 5, 20L * 30));
            tasks.add(Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::payTowns, 20L * 50, 20L * 60));
        }
        // 1秒ごと: 会社チャットを配る
        tasks.add(Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::pollChat, 40L, 20L));
    }

    /** 会社の土地の写しを読み直す（非同期スレッドから呼んでよい）。 */
    public void refreshLand() {
        net.domcraft.domcompany.service.LandWorld w = landWorld;
        if (w == null) {
            return;
        }
        try {
            w.setSnapshot(land.snapshot());
        } catch (SQLException | RuntimeException e) {
            getLogger().log(Level.WARNING, "会社の土地を読み直せませんでした", e);
        }
    }

    /** 町への地代を入れる（Towny の口座はメインスレッドで触る）。 */
    private void payTowns() {
        net.domcraft.domcompany.service.LandWorld w = landWorld;
        if (w == null) {
            return;
        }
        List<net.domcraft.domcompany.service.LandService.TownPayout> ps;
        try {
            ps = land.claimTownPayouts(settings.serverName, System.currentTimeMillis());
        } catch (SQLException | RuntimeException e) {
            getLogger().log(Level.WARNING, "町への地代を拾えませんでした", e);
            return;
        }
        if (ps.isEmpty()) {
            return;
        }
        Bukkit.getScheduler().runTask(this, () -> {
            for (net.domcraft.domcompany.service.LandService.TownPayout p : ps) {
                String result;
                try {
                    // 契約した町に入れる（区画がいま別の町のものでも、契約の相手はこの町。町が無ければ失敗として運営へ）
                    result = w.depositToTown(p.townUuid(), p.amount().doubleValue(), "会社の地代: " + p.memo()) ? "OK" : "町の口座に入れられなかった";
                } catch (RuntimeException e) {
                    getLogger().log(Level.WARNING, "町への地代の入金に失敗しました", e);
                    result = "例外: " + e.getClass().getSimpleName();
                }
                String r = result;
                runAsync(() -> land.finishTownPayout(p, r, System.currentTimeMillis()));
            }
        });
    }

    private void stopTasks() {
        for (BukkitTask t : tasks) {
            t.cancel();
        }
        tasks.clear();
    }

    private void pollChat() {
        if (chatPolling) {
            return;
        }
        chatPolling = true;
        try {
            if (chatCursor < 0) {
                chatCursor = chat.lastId();
                return;
            }
            ChatService.Batch b = chat.poll(chatCursor);
            chatCursor = b.lastId();
            if (b.messages().isEmpty()) {
                return;
            }
            Bukkit.getScheduler().runTask(this, () -> {
                for (ChatService.Message m : b.messages()) {
                    String line = "§b[社:" + m.tag() + "] §f" + m.name() + "§7: §f" + m.text();
                    for (UUID u : b.members().getOrDefault(m.companyId(), java.util.Set.of())) {
                        Player p = Bukkit.getPlayer(u);
                        if (p != null) {
                            p.sendMessage(line);
                        }
                    }
                }
            });
        } catch (SQLException | RuntimeException e) {
            getLogger().log(Level.FINE, "会社チャットの読み込みに失敗しました", e);
        } finally {
            chatPolling = false;
        }
    }

    private void sweep() {
        try {
            long now0 = System.currentTimeMillis();
            List<Payout> extraPayouts = new ArrayList<>();
            try {
                extraPayouts.addAll(payroll.runDue(now0));
                chat.cleanup(now0);
            } catch (SQLException | RuntimeException e) {
                getLogger().log(Level.WARNING, "給与・チャットの定期処理に失敗しました", e);
            }
            for (SweepTask t : sweepTasks) {
                try {
                    extraPayouts.addAll(t.run(now0));
                } catch (SQLException | RuntimeException e) {
                    getLogger().log(Level.WARNING, "定期処理に失敗しました", e);
                }
            }
            if (!extraPayouts.isEmpty()) {
                Bukkit.getScheduler().runTask(this, () -> pay(extraPayouts));
            }
            try {
                List<FinanceService.Collection> cols = finance.collectDue(now0);
                if (!cols.isEmpty()) {
                    Bukkit.getScheduler().runTask(this, () -> collect(cols));
                }
            } catch (SQLException | RuntimeException e) {
                getLogger().log(Level.WARNING, "返済の取り立てに失敗しました", e);
            }
            collectDebts(null, now0);
            List<Payout> payouts = sweeper.runOnce(System.currentTimeMillis());
            if (!payouts.isEmpty()) {
                Bukkit.getScheduler().runTask(this, () -> pay(payouts));
            }
        } catch (SQLException | RuntimeException e) {
            getLogger().log(Level.WARNING, "定期処理に失敗しました", e);
        }
    }

    /** 貸付の返済をプレイヤーの所持金から引く（メインスレッド）。結果は非同期で記録する。 */
    private void collect(List<FinanceService.Collection> cols) {
        for (FinanceService.Collection col : cols) {
            OfflinePlayer op = Bukkit.getOfflinePlayer(col.borrower());
            boolean ok = economy.has(op, col.amount().doubleValue()) && economy.withdraw(op, col.amount().doubleValue());
            runAsync(() -> {
                // 引いたのに受け取れない分（その間に完済した・貸し手が解散した）は借り手へ返す。
                // DB の一時的なエラーは待って書き直す（書けないまま時間切れになると、運営が手で直すことになる）
                GovernanceService.Payout back = null;
                for (int i = 0; ; i++) {
                    try {
                        back = finance.applyCollection(col, ok, System.currentTimeMillis());
                        break;
                    } catch (SQLException e) {
                        if (i >= 4) {
                            throw e;
                        }
                        Thread.sleep(1000L << i);
                    }
                }
                if (back != null) {
                    pay(List.of(back));
                }
                collectDebts(null, System.currentTimeMillis());
            });
        }
    }

    /** 非同期から呼ぶ。ログイン時は本人・保証先、定期処理では全件を再回収する。 */
    public void collectDebts(UUID joining, long now) throws SQLException {
        pay(finance.debts().collectAll(joining, now));
        collectDebtWallet();
    }
    private void collectDebtWallet() throws SQLException {
        List<DebtService.Recovery> recoveries = finance.debts().claim(System.currentTimeMillis());
        if (recoveries.isEmpty()) return;
        Bukkit.getScheduler().runTask(this, () -> {
            for (DebtService.Recovery r : recoveries) {
                OfflinePlayer p = Bukkit.getOfflinePlayer(r.uuid());
                BigDecimal amount = BigDecimal.valueOf(Math.max(0, economy.balance(p))).setScale(2, RoundingMode.DOWN).min(r.amount());
                BigDecimal actual = amount.signum() > 0 && economy.withdraw(p, amount.doubleValue()) ? amount : BigDecimal.ZERO;
                runAsync(() -> {
                    for (int attempt = 0; ; attempt++) {
                        try {
                            pay(finance.debts().apply(r, actual, System.currentTimeMillis()));
                            break;
                        } catch (SQLException e) {
                            if (attempt >= 4) throw e;
                            Thread.sleep(1000L << attempt);
                        }
                    }
                    // 借り手のDB資産回収後、保証人の所持金の印ができていれば続ける。
                    collectDebtWallet();
                    deliverNotices();
                });
            }
        });
    }

    /** この台にいる運営に知らせる。 */
    public void notifyAdmins(String text) {
        Runnable r = () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.hasPermission("domcompany.admin")) {
                    p.sendMessage(PREFIX + "§d[運営] " + text);
                }
            }
            getLogger().info("[運営への通知] " + text);
        };
        if (Bukkit.isPrimaryThread()) {
            r.run();
        } else {
            Bukkit.getScheduler().runTask(this, r);
        }
    }

    /** 運営への通知を Discord に送る（非同期）。1件を1台だけが送る。 */
    private void sendAlerts() {
        try {
            for (OpsService.Alert a : ops.claimAlerts()) {
                String text = "【DomCompany】" + OpsService.label(a.action()) + (a.company() == null ? "" : " " + a.company())
                        + (a.target() == null ? "" : " / " + a.target()) + (a.reason() == null ? "" : "\n" + a.reason())
                        + "\n台: " + settings.serverName;
                notifyAdmins(OpsService.label(a.action()) + (a.company() == null ? "" : " " + a.company()) + (a.reason() == null ? "" : ": " + a.reason()));
                postDiscord(text);
            }
        } catch (SQLException | RuntimeException e) {
            getLogger().log(Level.WARNING, "運営への通知に失敗しました", e);
        }
    }

    private void postDiscord(String text) {
        try {
            String json = "{\"content\":\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"}";
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(settings.alertWebhook))
                    .header("Content-Type", "application/json")
                    .timeout(java.time.Duration.ofSeconds(10))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json)).build();
            int code = java.net.http.HttpClient.newHttpClient().send(req, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
            if (code >= 300) {
                getLogger().warning("Discord への通知が " + code + " で失敗しました（webhook の値は出しません）");
            }
        } catch (Exception e) {
            getLogger().warning("Discord への通知に失敗しました: " + e.getClass().getSimpleName());
        }
    }

    /** 第3段以降の定期処理（決算・総会の締め・金融・TOB など）。 */
    @FunctionalInterface
    public interface SweepTask {
        List<Payout> run(long now) throws SQLException;
    }

    private final List<SweepTask> sweepTasks = new ArrayList<>();

    public void addSweepTask(SweepTask t) {
        sweepTasks.add(t);
    }

    // ------------------------------------------------------------------ スレッドの往復

    /**
     * 本人の所持金から amount を引いてから DB の処理を走らせる。処理が失敗したら返金する。
     * メインスレッドから呼ぶ。
     */
    public <T> void charge(Player p, java.math.BigDecimal amount, DbTask<T> task, Consumer<T> onOk) {
        if (amount.signum() > 0) {
            if (!economy.has(p, amount.doubleValue())) {
                error(p, "所持金が足りません（必要 " + Money.format(amount) + "）。");
                return;
            }
            if (!economy.withdraw(p, amount.doubleValue())) {
                error(p, "所持金から引き落とせませんでした。");
                return;
            }
        }
        async(p, () -> {
            try {
                return task.run();
            } catch (Exception e) {
                if (amount.signum() > 0) {
                    Bukkit.getScheduler().runTask(this, () -> {
                        if (economy.deposit(p, amount.doubleValue())) {
                            msg(p, "§7" + Money.format(amount) + " を返しました。");
                        } else {
                            getLogger().severe("返金に失敗しました。手で直してください: " + p.getName() + " " + amount.toPlainString());
                        }
                    });
                }
                throw e;
            }
        }, onOk);
    }

    /** 品を渡す。入らない分は足元に落とす（オフラインなら最後にいた場所）。メインスレッドから呼ぶ。 */
    public void give(Player p, List<ItemStack> items) {
        for (ItemStack it : items) {
            if (it == null || it.getAmount() <= 0) {
                continue;
            }
            if (p.isOnline()) {
                for (ItemStack over : p.getInventory().addItem(it).values()) {
                    p.getWorld().dropItemNaturally(p.getLocation(), over);
                }
            } else {
                getLogger().warning("オフラインの " + p.getName() + " に渡せなかった品を足元に落とします: " + it.getType() + " x" + it.getAmount());
                p.getWorld().dropItemNaturally(p.getLocation(), it);
            }
        }
    }

    /** DB を非同期で触り、結果をメインスレッドで受け取る。失敗はそのまま sender に伝える。 */
    public <T> void async(CommandSender to, DbTask<T> task, Consumer<T> onMain) {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                T result = task.run();
                if (onMain != null) {
                    Bukkit.getScheduler().runTask(this, () -> {
                        try {
                            onMain.accept(result);
                        } catch (CompanyException e) {
                            error(to, e.getMessage());
                        }
                    });
                }
            } catch (CompanyException e) {
                error(to, e.getMessage());
            } catch (Exception e) {
                getLogger().log(Level.WARNING, "処理に失敗しました", e);
                error(to, "内部エラーが起きました。運営に連絡してください。");
            }
        });
    }

    /** 非同期で実行する（結果を受け取らない）。 */
    public void runAsync(DbRunnable task) {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                task.run();
            } catch (Exception e) {
                getLogger().log(Level.WARNING, "非同期処理に失敗しました", e);
            }
        });
    }

    public void msg(CommandSender to, String text) {
        sendOnMain(to, PREFIX + text);
    }

    public void error(CommandSender to, String text) {
        sendOnMain(to, PREFIX + "§c" + text);
    }

    private void sendOnMain(CommandSender to, String text) {
        if (to == null) {
            return;
        }
        if (Bukkit.isPrimaryThread()) {
            to.sendMessage(text);
        } else {
            Bukkit.getScheduler().runTask(this, () -> to.sendMessage(text));
        }
    }

    public List<UUID> onlineUuids() {
        List<UUID> out = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            out.add(p.getUniqueId());
        }
        return out;
    }

    /** この台にいる人の未読の通知を出す。メインスレッドから呼んでも、非同期から呼んでもよい。 */
    public void deliverNotices() {
        if (!Bukkit.isPrimaryThread()) {
            Bukkit.getScheduler().runTask(this, this::deliverNotices);
            return;
        }
        List<UUID> online = onlineUuids();
        if (online.isEmpty()) {
            return;
        }
        runAsync(() -> {
            long now = System.currentTimeMillis();
            deliverInbox(online, now);
            List<CompanyStorage.Notice> unread = storage.db.read(c -> storage.unreadNotices(c, online));
            List<CompanyStorage.Notice> mine = new ArrayList<>();
            for (CompanyStorage.Notice n : unread) {
                if (storage.db.read(c -> storage.markRead(c, n.id(), now))) {
                    mine.add(n);
                }
            }
            if (mine.isEmpty()) {
                return;
            }
            Bukkit.getScheduler().runTask(this, () -> {
                for (CompanyStorage.Notice n : mine) {
                    Player p = Bukkit.getPlayer(n.uuid());
                    if (p != null) {
                        p.sendMessage(PREFIX + "§e" + n.text());
                    }
                }
            });
            List<UUID> touched = new ArrayList<>();
            for (CompanyStorage.Notice n : mine) {
                if (!touched.contains(n.uuid())) {
                    touched.add(n.uuid());
                }
            }
            cache.refresh(touched);
        });
    }

    /**
     * 人へのお金を渡す。本人がこの台にいればその場で Vault に入れ、いなければ受け取り待ちに置いて、
     * 本人がいる台（ログインした台）で渡す。別の台にいる人の所持金を外から触ると、その台の Vault の
     * キャッシュ（3秒同期）とぶつかって消えることがあるため。メインスレッドから呼ぶ。
     */
    public void pay(List<Payout> payouts) {
        if (payouts.isEmpty()) {
            return;
        }
        if (!Bukkit.isPrimaryThread()) {
            Bukkit.getScheduler().runTask(this, () -> pay(payouts));
            return;
        }
        List<Payout> here = new ArrayList<>();
        List<Payout> later = new ArrayList<>();
        for (Payout p : payouts) {
            if (Bukkit.getPlayer(p.to()) != null) {
                here.add(p);
            } else {
                later.add(p);
            }
        }
        if (!later.isEmpty()) {
            runAsync(() -> ops.enqueue(later, System.currentTimeMillis()));
        }
        depositNow(here);
    }

    /** 受け取り待ちのうち、この台にいる人の分を渡す（非同期スレッドから呼ぶ）。 */
    private void deliverInbox(List<UUID> online, long now) throws SQLException {
        List<UUID> eligible = storage.db.read(c -> {
            List<UUID> out = new ArrayList<>();
            for (UUID uuid : online) if (finance.debts().outstanding(c, uuid).signum() <= 0) out.add(uuid);
            return out;
        });
        List<OpsService.Pending> mine = ops.claim(eligible, now);
        if (mine.isEmpty()) {
            return;
        }
        Bukkit.getScheduler().runTask(this, () -> {
            for (OpsService.Pending p : mine) {
                Player pl = Bukkit.getPlayer(p.uuid());
                if (pl == null) {
                    runAsync(() -> ops.unclaim(p.id()));
                    continue;
                }
                if (economy.deposit(pl, p.amount().doubleValue())) {
                    pl.sendMessage(PREFIX + "§a" + Money.format(p.amount()) + " を受け取りました §7（" + p.memo() + "）");
                    getLogger().info("受け取り: " + p.memo() + " → " + pl.getName() + " " + Money.format(p.amount()));
                } else {
                    failed(new Payout(p.companyId(), p.uuid(), p.amount(), p.refund(), p.memo()));
                }
            }
        });
    }

    /** この台にいる人へ、いま Vault で入れる（メインスレッド）。 */
    private void depositNow(List<Payout> payouts) {
        for (Payout p : payouts) {
            OfflinePlayer op = Bukkit.getOfflinePlayer(p.to());
            boolean ok = economy.deposit(op, p.amount().doubleValue());
            if (ok) {
                getLogger().info("支払い: " + p.memo() + " → " + op.getName() + " " + Money.format(p.amount()));
                continue;
            }
            failed(p);
        }
    }

    /** Vault に入れられなかった支払い。出金は会社へ戻し、それ以外は運営が直せるように記録する。 */
    private void failed(Payout p) {
        if (p.refundToCompany()) {
            runAsync(() -> bank.refund(p.to(), p.companyId(), p.amount(), null, false,
                    "振り込めなかったので戻す: " + p.memo(), System.currentTimeMillis()));
            return;
        }
        getLogger().severe("支払いに失敗しました。手で直してください: " + p.memo() + " → " + p.to() + " " + p.amount().toPlainString());
        runAsync(() -> storage.db.tx(c -> {
            storage.adminLog(c, null, p.companyId(), p.to(), "PAYOUT_FAILED",
                    p.memo() + " " + p.amount().toPlainString(), System.currentTimeMillis());
            return null;
        }));
    }

    // ------------------------------------------------------------------ 参照

    public Settings settings() {
        return settings;
    }

    public CompanyStorage storage() {
        return storage;
    }

    public GovernanceService governance() {
        return governance;
    }

    public CompanyService companies() {
        return companies;
    }

    public BankService bank() {
        return bank;
    }

    public AdminService admin() {
        return admin;
    }

    public CompanyCache cache() {
        return cache;
    }

    public CompanyMenu menu() {
        return menu;
    }

    public VaultEconomy economy() {
        return economy;
    }

    public VaultService vault() {
        return vault;
    }

    public BuybackService buyback() {
        return buyback;
    }

    public ShopService shop() {
        return shop;
    }

    public PayrollService payroll() {
        return payroll;
    }

    public ChatService chat() {
        return chat;
    }

    public StockService stocks() {
        return stocks;
    }

    public GroupService group() {
        return group;
    }

    public MeetingService meetings() {
        return meetings;
    }

    public MarketService market() {
        return market;
    }

    public FinanceService finance() {
        return finance;
    }

    public OpsService ops() {
        return ops;
    }

    public VaultMenu vaultMenu() {
        return vaultMenu;
    }

    public DeliverMenu deliverMenu() {
        return deliverMenu;
    }

    public net.domcraft.domcompany.menu.IndustryMenu industryMenu() {
        return industryMenu;
    }

    public net.domcraft.domcompany.service.LandService land() {
        return land;
    }

    /** Towny のある台でだけ null でない。 */
    public net.domcraft.domcompany.service.LandWorld landWorld() {
        return landWorld;
    }

    public ShopMenu shopMenu() {
        return shopMenu;
    }

    public CompanyCommand companyCommand() {
        return companyCommand;
    }
}
