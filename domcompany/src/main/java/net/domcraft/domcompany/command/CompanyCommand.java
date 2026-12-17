package net.domcraft.domcompany.command;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.CompanyType;
import net.domcraft.domcompany.model.Industry;
import net.domcraft.domcompany.model.LedgerEntry;
import net.domcraft.domcompany.model.PendingAction;
import net.domcraft.domcompany.model.Perm;
import net.domcraft.domcompany.model.Rank;
import net.domcraft.domcompany.service.BankService;
import net.domcraft.domcompany.service.CompanyException;
import net.domcraft.domcompany.service.CompanyService.Ctx;
import net.domcraft.domcompany.service.Money;
import net.domcraft.domcompany.storage.CompanyStorage;
import net.domcraft.domcompany.storage.CompanyStorage.RankSetting;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

/** /company。DB は非同期、Vault はメインスレッド（{@link DomCompanyPlugin#async}）。 */
public final class CompanyCommand implements CommandExecutor, TabCompleter {

    private static final long CONFIRM_MILLIS = 30_000L;
    private static final int PAGE = 10;

    private record Confirm(String what, Runnable action, long expiresAt) {
    }

    private static final List<String> SUBS = List.of("help", "create", "confirm", "info", "list", "use",
            "invite", "invites", "accept", "deny", "leave", "kick", "rank", "ranks", "vice", "transfer",
            "disband", "pending", "cancel", "bank", "levelup", "type", "industry", "land",
            "vault", "buyback", "deliver", "shop", "salary", "payslip", "bonus", "chat",
            "stock", "meeting", "group", "subsidiary", "fund", "market", "tob", "report",
            "bankrate", "deposit", "loan", "credit");

    private final DomCompanyPlugin plugin;
    private final Map<UUID, Confirm> confirms = new ConcurrentHashMap<>();
    private final EconomyCommands economy;
    private final List<SubHandler> extra = new ArrayList<>();

    /** 第3段以降のサブコマンドを足す口。扱ったら true。 */
    @FunctionalInterface
    public interface SubHandler {
        boolean handle(Player p, String sub, String[] args);
    }

    public CompanyCommand(DomCompanyPlugin plugin) {
        this.plugin = plugin;
        this.economy = new EconomyCommands(plugin);
    }

    public void addHandler(SubHandler h) {
        extra.add(h);
    }

    /** ほかのサブコマンドから確認つきの操作を頼むとき用。 */
    public void confirmThen(Player p, String what, Runnable action) {
        ask(p, what, action);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("ゲーム内から使ってください。運営用は /companyadmin です。");
            return true;
        }
        if (args.length == 0) {
            plugin.menu().open(p);
            return true;
        }
        try {
            dispatch(p, args[0].toLowerCase(Locale.ROOT), Arrays.copyOfRange(args, 1, args.length));
        } catch (CompanyException e) {
            plugin.error(p, e.getMessage());
        }
        return true;
    }

    private void dispatch(Player p, String sub, String[] a) {
        UUID u = p.getUniqueId();
        long now = System.currentTimeMillis();
        switch (sub) {
            case "help", "?" -> help(p);
            case "create" -> create(p, a);
            case "confirm" -> {
                if (a.length > 0 && a[0].matches("[0-9]+")) MarketCommands.confirmLoan(plugin, p, parseId(a[0]));
                else if (a.length == 0) confirm(p);
                else throw new CompanyException("使い方: /company confirm [契約番号]");
            }
            case "info" -> info(p, opt(a, 0));
            case "list" -> list(p, page(a, 0));
            case "use" -> plugin.async(p, () -> plugin.companies().use(u, need(a, 0, "/company use <タグ>")), co -> {
                plugin.msg(p, "操作する会社を " + co.display() + " にしました。");
                refreshCache(u);
            });
            case "invite" -> plugin.async(p, () -> plugin.companies().invite(u, opt(a, 1),
                    need(a, 0, "/company invite <名前> [タグ]"), now), msg -> {
                plugin.msg(p, msg);
                plugin.deliverNotices();
            });
            case "invites" -> invites(p);
            case "accept" -> plugin.async(p, () -> plugin.companies().accept(u, p.getName(),
                    need(a, 0, "/company accept <タグ>"), now), co -> {
                plugin.msg(p, co.display() + " に入社しました。");
                refreshCache(u);
                plugin.deliverNotices();
            });
            case "deny" -> plugin.async(p, () -> {
                plugin.companies().deny(u, need(a, 0, "/company deny <タグ>"));
                return null;
            }, v -> plugin.msg(p, "招待を断りました。"));
            case "leave" -> {
                String tag = opt(a, 0);
                ask(p, "会社を退社します" + (tag == null ? "" : "（" + tag + "）"), () -> plugin.async(p,
                        () -> plugin.companies().leave(u, tag, System.currentTimeMillis()), co -> {
                            plugin.msg(p, co.display() + " を退社しました。");
                            refreshCache(u);
                            plugin.deliverNotices();
                        }));
            }
            case "kick" -> plugin.async(p, () -> plugin.companies().kick(u, opt(a, 1),
                    need(a, 0, "/company kick <名前> [タグ]"), now), msg -> {
                plugin.msg(p, msg);
                plugin.deliverNotices();
            });
            case "rank" -> {
                String name = need(a, 0, "/company rank <名前> <幹部|平社員|見習い> [タグ]");
                Rank r = Rank.parse(need(a, 1, "/company rank <名前> <幹部|平社員|見習い> [タグ]"));
                if (r == null) {
                    throw new CompanyException("階級は 幹部 / 平社員 / 見習い のどれかです。");
                }
                plugin.async(p, () -> plugin.companies().setRank(u, opt(a, 2), name, r, now), msg -> {
                    plugin.msg(p, msg);
                    plugin.deliverNotices();
                });
            }
            case "ranks" -> ranks(p, opt(a, 0));
            case "vice" -> {
                String mode = need(a, 0, "/company vice <add|remove> <名前> [タグ]").toLowerCase(Locale.ROOT);
                PendingAction.Kind kind = switch (mode) {
                    case "add", "任命" -> PendingAction.Kind.APPOINT_VICE;
                    case "remove", "解任" -> PendingAction.Kind.DISMISS_VICE;
                    default -> throw new CompanyException("/company vice <add|remove> <名前> [タグ]");
                };
                String name = need(a, 1, "/company vice <add|remove> <名前> [タグ]");
                major(p, kind, name, opt(a, 2));
            }
            case "transfer" -> {
                String name = need(a, 0, "/company transfer <名前> [タグ]");
                ask(p, "社長を " + name + " に交代する申請をします（24時間の猶予つき）",
                        () -> major(p, PendingAction.Kind.TRANSFER_PRESIDENT, name, opt(a, 1)));
            }
            case "disband" -> ask(p, "会社を解散する申請をします（24時間の猶予つき。残高は社長へ）",
                    () -> major(p, PendingAction.Kind.DISBAND, null, opt(a, 0)));
            case "pending" -> pending(p, opt(a, 0));
            case "cancel" -> {
                long id = parseId(need(a, 0, "/company cancel <番号>"));
                plugin.async(p, () -> plugin.governance().cancel(u, id, System.currentTimeMillis()), pa -> {
                    plugin.msg(p, "申請 #" + id + "（" + pa.kind().label() + "）を取り消しました。");
                    plugin.deliverNotices();
                });
            }
            case "bank" -> bank(p, a);
            case "levelup" -> {
                String tag = opt(a, 0);
                ask(p, "会社レベルを上げます（昇格費は会社口座から）", () -> plugin.async(p,
                        () -> plugin.companies().levelUp(u, tag, System.currentTimeMillis()), msg -> {
                            plugin.msg(p, msg);
                            refreshCache(u);
                            plugin.deliverNotices();
                        }));
            }
            case "type" -> {
                CompanyType t = CompanyType.parse(need(a, 0, "/company type <個人|法人> [タグ]"));
                if (t == null) {
                    throw new CompanyException("会社の形は 個人 / 法人 のどちらかです。");
                }
                String cost = t == CompanyType.CORPORATION
                        ? "（会社口座から " + Money.format(plugin.settings().toCorpCost) + "。資本金が "
                        + Money.format(plugin.settings().toCorpCapitalAdd) + " 増えます）" : "（返金はありません）";
                ask(p, t.label() + " に変更します" + cost, () -> plugin.async(p,
                        () -> plugin.companies().changeType(u, opt(a, 1), t, System.currentTimeMillis()), msg -> {
                            plugin.msg(p, msg);
                            refreshCache(u);
                            plugin.deliverNotices();
                        }));
            }
            case "industry" -> industry(p, a);
            default -> {
                if (economy.handle(p, sub, a)) {
                    return;
                }
                for (SubHandler h : extra) {
                    if (h.handle(p, sub, a)) {
                        return;
                    }
                }
                plugin.error(p, "知らないサブコマンドです。/company help");
            }
        }
    }

    // ------------------------------------------------------------------ 業種

    /**
     * /company industry                    画面を開く
     * /company industry show [タグ]         いまの構成と次の段の費用
     * /company industry name <名前>         名前だけ変える
     * /company industry set <項目> <段>     段を変える（shop / vault / buyback / lease / bank）
     * /company industry preset <ひな形>     ひな形の構成にする（名前も変わる）
     */
    private void industry(Player p, String[] a) {
        UUID u = p.getUniqueId();
        String mode = a.length == 0 ? "gui" : a[0].toLowerCase(Locale.ROOT);
        switch (mode) {
            case "gui" -> plugin.industryMenu().open(p, null);
            case "show" -> plugin.async(p, () -> plugin.companies().industryLines(plugin.companies().view(u, opt(a, 1)).co()),
                    l -> sendLines(p, l));
            case "name", "set", "preset" -> plugin.async(p, () -> plugin.companies().view(u, null).co(), co -> {
                Industry cur = co.industry();
                Industry next;
                if (mode.equals("name")) {
                    String name = String.join(" ", Arrays.copyOfRange(a, 1, a.length)).trim();
                    plugin.companies().validateIndustryName(name);
                    next = cur.named(name);
                } else if (mode.equals("preset")) {
                    next = plugin.settings().preset(need(a, 1, "/company industry preset <ひな形>"));
                    if (next == null) {
                        throw new CompanyException("ひな形は " + String.join(" / ", plugin.settings().industryPresets.keySet()) + " です。");
                    }
                } else {
                    String usage = "/company industry set <shop|vault|buyback|lease|bank> <段>";
                    Industry.Option o = Industry.Option.parse(need(a, 1, usage));
                    if (o == null) {
                        throw new CompanyException("使い方: " + usage);
                    }
                    int lv;
                    try {
                        lv = Integer.parseInt(need(a, 2, usage));
                    } catch (NumberFormatException e) {
                        throw new CompanyException("段は数字で書いてください。");
                    }
                    next = cur.with(o, lv);
                }
                plugin.companies().validateIndustry(co.type(), next);
                BigDecimal cost = plugin.companies().industryChangeCost(cur, next);
                Settings s = plugin.settings();
                ask(p, "業種を「" + next.label() + "（" + next.summary() + "）」にします。会社口座から " + Money.format(cost)
                        + "、業種の維持費は週 " + Money.format(s.industryWeekly(cur)) + " → " + Money.format(s.industryWeekly(next))
                        + "（変えたら " + (s.industryCooldownMillis / Settings.DAY) + " 日は変えられません）",
                        () -> plugin.async(p, () -> plugin.companies().changeIndustry(u, co.tag(), next, cost,
                                System.currentTimeMillis()), msg -> {
                            plugin.msg(p, msg);
                            refreshCache(u);
                            plugin.deliverNotices();
                        }));
            });
            default -> {
                plugin.msg(p, "業種（名前を自由に付け、項目の段を上げるほど初期費用と維持費が上がる）");
                p.sendMessage("§f/company industry §7画面で組み立てる   show §7いまの構成と次の段の費用");
                p.sendMessage("§f/company industry name <名前> §7名前を変える");
                p.sendMessage("§f/company industry set <shop|vault|buyback|lease|bank> <段> §7段を変える");
                p.sendMessage("§f/company industry preset <" + String.join("|", plugin.settings().industryPresets.keySet()) + "> §7ひな形にする");
            }
        }
    }

    // ------------------------------------------------------------------ 設立

    private void create(Player p, String[] a) {
        String usage = "/company create <個人|法人> <業種> <タグ> <社名>";
        if (a.length < 4) {
            throw new CompanyException("使い方: " + usage + "（業種はひな形 " + String.join(" / ", plugin.settings().industryPresets.keySet())
                    + " か、好きな名前。名前だけなら追加の費用なし。中身はあとで /company industry で組み立てられる）");
        }
        CompanyType type = CompanyType.parse(a[0]);
        if (type == null) {
            throw new CompanyException("会社の形は 個人（個人事業）か 法人です。");
        }
        Industry industry = plugin.companies().parseIndustry(a[1]);
        plugin.companies().validateIndustry(type, industry);
        String tag = a[2].toUpperCase(Locale.ROOT);
        String name = String.join(" ", Arrays.copyOfRange(a, 3, a.length)).trim();
        BigDecimal cost = plugin.companies().foundingCost(type, industry);
        BigDecimal capital = plugin.companies().foundingCapital(type);
        BigDecimal industryCost = plugin.settings().industryCost(industry);
        UUID u = p.getUniqueId();
        plugin.async(p, () -> {
            plugin.companies().validateCreate(u, tag, name);
            return null;
        }, v -> ask(p, "[" + tag + "] " + name + "（" + type.label() + "・" + industry.label() + "：" + industry.summary() + "）を設立します。"
                + "設立費 " + Money.format(cost) + "（うち " + Money.format(capital) + " が資本金として会社口座へ"
                + (industryCost.signum() > 0 ? "、業種の初期費用 " + Money.format(industryCost) + " を含む・業種の維持費 週 "
                + Money.format(plugin.settings().industryWeekly(industry)) : "") + "）", () -> {
            if (!plugin.economy().has(p, cost.doubleValue())) {
                plugin.error(p, "所持金が足りません（設立費 " + Money.format(cost) + "）。");
                return;
            }
            if (!plugin.economy().withdraw(p, cost.doubleValue())) {
                plugin.error(p, "設立費を引き落とせませんでした。");
                return;
            }
            plugin.async(p, () -> {
                try {
                    return plugin.companies().create(u, p.getName(), type, industry, tag, name, System.currentTimeMillis());
                } catch (Exception e) {
                    refundOnMain(p, cost, "設立できなかったので設立費を返しました。");
                    throw e;
                }
            }, co -> {
                plugin.msg(p, "§a" + co.display() + " を設立しました。/company で会社の画面を開けます。");
                refreshCache(u);
            });
        }));
    }

    // ------------------------------------------------------------------ 口座

    private void bank(Player p, String[] a) {
        UUID u = p.getUniqueId();
        String mode = a.length == 0 ? "show" : a[0].toLowerCase(Locale.ROOT);
        switch (mode) {
            case "show", "info" -> plugin.async(p, () -> plugin.companies().view(u, opt(a, 1)), x -> {
                Company co = x.co();
                plugin.msg(p, co.display() + " の口座");
                p.sendMessage("§7残高: §a" + Money.format(co.balance()));
                p.sendMessage("§7自由に使える額: §f" + Money.format(co.free(plugin.settings().reserveRatio))
                        + " §8(預金の保全分を除いた額)");
                p.sendMessage("§7資本金: §f" + Money.format(co.capital()));
                if (!x.officer()) {
                    RankSetting rs = x.setting(x.me().rank());
                    p.sendMessage("§7あなたの1日の出金上限: §f" + (Perm.WITHDRAW.in(rs.perms()) ? Money.format(rs.dailyLimit()) : "出金の権限なし"));
                }
                p.sendMessage("§7入金 /company bank deposit <金額>  出金 /company bank withdraw <金額>  台帳 /company bank log");
            });
            case "deposit", "入金" -> {
                BigDecimal amount = Money.parse(need(a, 1, "/company bank deposit <金額> [メモ]"));
                String memo = rest(a, 2);
                plugin.async(p, () -> plugin.bank().checkDeposit(u, null), co -> {
                    if (!plugin.economy().has(p, amount.doubleValue())) {
                        plugin.error(p, "所持金が足りません。");
                        return;
                    }
                    if (!plugin.economy().withdraw(p, amount.doubleValue())) {
                        plugin.error(p, "引き落とせませんでした。");
                        return;
                    }
                    plugin.async(p, () -> {
                        try {
                            return plugin.bank().credit(u, co.id(), amount, memo, System.currentTimeMillis());
                        } catch (Exception e) {
                            refundOnMain(p, amount, "入金できなかったので返しました。");
                            throw e;
                        }
                    }, after -> plugin.msg(p, co.display() + " に " + Money.format(amount) + " を入金しました（残高 "
                            + Money.format(after) + "）。"));
                });
            }
            case "withdraw", "出金" -> {
                BigDecimal amount = Money.parse(need(a, 1, "/company bank withdraw <金額> [メモ]"));
                String memo = rest(a, 2);
                plugin.async(p, () -> plugin.bank().debit(u, null, amount, memo, System.currentTimeMillis()), w -> {
                    if (w.kind() == BankService.WithdrawKind.PENDING) {
                        plugin.msg(p, "§e残高の " + plugin.settings().largeWithdrawRatio.multiply(new BigDecimal(100)).stripTrailingZeros().toPlainString()
                                + "% を超えるので、大口出金として申請しました（#" + w.pendingId() + "）。"
                                + (plugin.settings().pendingMillis / Settings.HOUR) + "時間後に支払われます。取消: /company cancel " + w.pendingId());
                        plugin.deliverNotices();
                        return;
                    }
                    if (!p.isOnline()) {
                        // 申請のあいだに台を移った・抜けた。別の台の所持金に触らず、受け取り待ちで渡す
                        plugin.pay(java.util.List.of(new net.domcraft.domcompany.service.GovernanceService.Payout(
                                w.companyId(), u, amount, false, "会社口座からの出金（" + w.display() + "）")));
                        return;
                    }
                    if (plugin.economy().deposit(p, amount.doubleValue())) {
                        plugin.msg(p, w.display() + " から " + Money.format(amount) + " を出金しました（残高 "
                                + Money.format(w.balanceAfter()) + "）。");
                        return;
                    }
                    plugin.error(p, "所持金に入れられなかったので、会社口座に戻します。");
                    plugin.runAsync(() -> plugin.bank().refund(u, w.companyId(), amount, w.day(), w.usedDailyLimit(),
                            "振り込めなかったので戻す", System.currentTimeMillis()));
                });
            }
            case "log", "台帳" -> {
                int page = a.length > 1 && a[1].matches("\\d+") ? page(a, 1) : 1;
                String childTag = a.length > 1 && !a[1].matches("\\d+") ? a[1] : null;
                plugin.async(p, () -> plugin.storage().db.read(c -> {
                    Company target;
                    if (childTag != null) {
                        target = plugin.storage().companyByTag(c, childTag.toUpperCase(Locale.ROOT));
                        if (target == null || !(plugin.storage().member(c, target.id(), u) != null
                                ? plugin.companies().ctx(c, u, target.tag(), false).can(Perm.VIEW_LOG)
                                : plugin.group().isAncestorOfficer(c, u, target))) {
                            throw new CompanyException("その会社の台帳は見られません（自社か、親会社の役員だけ）。");
                        }
                    } else {
                        Ctx x = plugin.companies().ctx(c, u, null, false);
                        if (!x.can(Perm.VIEW_LOG)) {
                            throw new CompanyException("台帳を見る権限がありません。");
                        }
                        target = x.co();
                    }
                    List<LedgerEntry> rows = plugin.storage().ledger(c, target.id(), (page - 1) * PAGE, PAGE);
                    int total = plugin.storage().countLedger(c, target.id());
                    List<String> out = new ArrayList<>();
                    out.add(target.display() + " の台帳（" + page + "/" + Math.max(1, (total + PAGE - 1) / PAGE) + "）");
                    for (LedgerEntry e : rows) {
                        out.add(Views.ledgerLine(e, plugin.settings().zone));
                    }
                    return out;
                }), lines -> sendLines(p, lines));
            }
            default -> plugin.error(p, "/company bank [deposit|withdraw|log]");
        }
    }

    private void refundOnMain(Player p, BigDecimal amount, String message) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (plugin.economy().deposit(p, amount.doubleValue())) {
                plugin.msg(p, message);
            } else {
                plugin.getLogger().severe("返金に失敗しました。手で直してください: " + p.getName() + " " + amount.toPlainString());
                plugin.error(p, "返金に失敗しました。運営に連絡してください。");
            }
        });
    }

    // ------------------------------------------------------------------ 重大操作

    private void major(Player p, PendingAction.Kind kind, String targetName, String tag) {
        UUID u = p.getUniqueId();
        plugin.async(p, () -> plugin.companies().requestMajor(u, tag, kind, targetName, System.currentTimeMillis()), id -> {
            plugin.msg(p, "§e" + kind.label() + " を申請しました（#" + id + "）。" + (plugin.settings().pendingMillis / Settings.HOUR)
                    + "時間後に実行されます。それまでは社長・副社長の誰でも /company cancel " + id + " で取り消せます。");
            plugin.deliverNotices();
        });
    }

    private void pending(Player p, String tag) {
        UUID u = p.getUniqueId();
        plugin.async(p, () -> plugin.storage().db.read(c -> {
            Ctx x = plugin.companies().ctx(c, u, tag, false);
            List<String> out = new ArrayList<>();
            out.add(x.co().display() + " の猶予中の申請");
            for (PendingAction pa : plugin.storage().pendingOf(c, x.co().id())) {
                out.add("§e#" + pa.id() + " §f" + pa.kind().label() + describeTarget(c, pa) + " §7→ "
                        + Views.time(pa.executeAt(), plugin.settings().zone) + " に実行");
            }
            if (out.size() == 1) {
                out.add("§7ありません。");
            }
            return out;
        }), lines -> sendLines(p, lines));
    }

    private String describeTarget(java.sql.Connection c, PendingAction pa) throws java.sql.SQLException {
        return switch (pa.kind()) {
            case TRANSFER_PRESIDENT, APPOINT_VICE, DISMISS_VICE -> {
                CompanyStorage.PlayerRow t = plugin.storage().player(c, UUID.fromString(pa.payload()), false);
                yield "（" + (t == null ? "?" : t.name()) + "）";
            }
            case LARGE_WITHDRAW -> "（" + Money.format(new BigDecimal(pa.payload())) + "）";
            default -> "";
        };
    }

    // ------------------------------------------------------------------ 表示

    private void info(Player p, String tag) {
        UUID u = p.getUniqueId();
        long now = System.currentTimeMillis();
        plugin.async(p, () -> plugin.storage().db.read(c -> {
            Company co;
            if (tag == null) {
                co = plugin.companies().ctx(c, u, null, false).co();
            } else {
                co = plugin.storage().companyByTag(c, tag.toUpperCase(Locale.ROOT));
                if (co == null) {
                    throw new CompanyException("タグ " + tag + " の会社はありません。");
                }
            }
            boolean inside = plugin.storage().member(c, co.id(), u) != null
                    || plugin.group().isAncestorOfficer(c, u, co);
            List<String> lines = Views.info(Views.load(c, plugin.storage(), co), plugin.settings(), inside, now);
            net.domcraft.domcompany.model.Company parent = plugin.group().parentOf(c, co);
            if (parent != null) {
                lines.add("§7親会社: §f" + parent.display());
            }
            return lines;
        }), lines -> sendLines(p, lines));
    }

    private void list(Player p, int page) {
        plugin.async(p, () -> plugin.storage().db.read(c -> {
            int total = plugin.storage().countActiveCompanies(c);
            List<String> out = new ArrayList<>();
            out.add("会社の一覧（" + page + "/" + Math.max(1, (total + PAGE - 1) / PAGE) + "、全 " + total + " 社）");
            for (Company co : plugin.storage().activeCompanies(c, (page - 1) * PAGE, PAGE)) {
                out.add("§f" + co.display() + " §7" + co.type().label() + "・" + co.industry().label() + "・Lv" + co.level()
                        + "・" + plugin.storage().countMembers(c, co.id()) + "人"
                        + (co.status() != net.domcraft.domcompany.model.CompanyStatus.ACTIVE ? "・" + co.status().label() : ""));
            }
            return out;
        }), lines -> sendLines(p, lines));
    }

    private void invites(Player p) {
        UUID u = p.getUniqueId();
        plugin.async(p, () -> plugin.storage().db.read(c -> plugin.storage().invitedCompanies(c, u, System.currentTimeMillis())), list -> {
            if (list.isEmpty()) {
                plugin.msg(p, "届いている招待はありません。");
                return;
            }
            plugin.msg(p, "届いている招待");
            for (Company co : list) {
                p.sendMessage("§f" + co.display() + " §7→ /company accept " + co.tag() + "  /company deny " + co.tag());
            }
        });
    }

    private void ranks(Player p, String tag) {
        UUID u = p.getUniqueId();
        plugin.async(p, () -> plugin.companies().view(u, tag), x -> {
            plugin.msg(p, x.co().display() + " の階級");
            for (Rank r : Rank.values()) {
                RankSetting rs = x.setting(r);
                if (r.isOfficer()) {
                    p.sendMessage("§f" + rs.displayName() + " §7(" + r.label() + ") 全権");
                    continue;
                }
                StringBuilder perms = new StringBuilder();
                for (Perm pm : Perm.values()) {
                    if (pm.in(rs.perms())) {
                        perms.append(perms.length() == 0 ? "" : "・").append(pm.label());
                    }
                }
                p.sendMessage("§f" + rs.displayName() + " §7(" + r.label() + ") " + (perms.length() == 0 ? "権限なし" : perms)
                        + (Perm.WITHDRAW.in(rs.perms()) ? " / 1日の出金上限 " + Money.format(rs.dailyLimit()) : ""));
            }
        });
    }

    private void help(Player p) {
        plugin.msg(p, "会社のコマンド（[タグ] は複数の会社に入っているときだけ）");
        String[] lines = {
                "/company §7会社の画面を開く",
                "/company create <個人|法人> <業種> <タグ> <社名> §7設立（個人 " + Money.format(plugin.settings().soleCost)
                        + " / 法人 " + Money.format(plugin.settings().corpCost) + "）",
                "/company info [タグ] §7会社の情報   /company list §7会社の一覧",
                "/company use <タグ> §7操作する会社を選ぶ",
                "/company invite <名前> §7招待   /company accept|deny <タグ> §7招待に答える   /company invites",
                "/company leave §7退社   /company kick <名前> §7除名",
                "/company rank <名前> <幹部|平社員|見習い> §7階級を変える   /company ranks §7階級と権限",
                "/company bank [deposit|withdraw|log] <金額> §7会社口座",
                "/company levelup §7会社レベルを上げる   /company type <個人|法人>   /company industry §7業種を組み立てる",
                "§e重大操作（24時間の猶予。社長・副社長の誰でも取り消せる）",
                "/company vice add|remove <名前>   /company transfer <名前>   /company disband",
                "/company pending §7猶予中の申請   /company cancel <番号> §7取り消し",
                "§e倉庫・給与・買い取り・ショップ・チャット",
                "/company vault [ページ] §7会社倉庫   /company vault set|log|claim",
                "/company salary §7給与   /company bonus <all|階級|名前> <金額> §7賞与   /company payslip §7明細",
                "/company buyback §7買取表   /company deliver §7納品   /shop <タグ> §7会社ショップ   /cc <発言> §7会社チャット",
                "§e土地（Main の町の区画を週の地代で借りる）",
                "/company land list | rent <番号> | mine | cancel <番号> | info   §7町長: offer | withdraw | notice | town",
                "§e金融（法人で、業種に銀行がある会社）",
                "/company deposit | loan help | credit | bankrate",
                "/company loan offer <相手> <元本> <利率%> <間隔日> <回数|利息のみ> [保証人:名前] [担保:額]",
                "/company confirm <契約番号> | loan repay <番号> [-c]",
                "/company loan request <銀行タグ> <元本> <方式> <間隔日> [回数] [-c]",
                "/company loan requests [タグ] | loan reject|cancel <依頼番号>",
        };
        for (String l : lines) {
            p.sendMessage("§f" + l);
        }
        if (plugin.settings().stockEnabled) {
            p.sendMessage("§e株・グループ・取引所（/company stock help などで詳しく）");
            p.sendMessage("§f/company stock | meeting | group | subsidiary | fund | market | tob | report");
        }
    }

    // ------------------------------------------------------------------ 確認

    private void ask(Player p, String what, Runnable action) {
        confirms.put(p.getUniqueId(), new Confirm(what, action, System.currentTimeMillis() + CONFIRM_MILLIS));
        plugin.msg(p, "§e" + what + "。よければ 30 秒以内に /company confirm");
    }

    private void confirm(Player p) {
        Confirm c = confirms.remove(p.getUniqueId());
        if (c == null || c.expiresAt() < System.currentTimeMillis()) {
            plugin.error(p, "確認待ちの操作はありません（30 秒で切れます）。");
            return;
        }
        c.action().run();
    }

    // ------------------------------------------------------------------ 補助

    private void refreshCache(UUID u) {
        plugin.runAsync(() -> plugin.cache().refresh(List.of(u)));
    }

    private void sendLines(CommandSender to, List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            to.sendMessage(i == 0 ? DomCompanyPlugin.PREFIX + lines.get(i) : lines.get(i));
        }
    }

    private static String need(String[] a, int i, String usage) {
        if (a.length <= i || a[i].isBlank()) {
            throw new CompanyException("使い方: " + usage);
        }
        return a[i];
    }

    private static String opt(String[] a, int i) {
        return a.length > i && !a[i].isBlank() ? a[i] : null;
    }

    private static String rest(String[] a, int from) {
        return a.length > from ? String.join(" ", Arrays.copyOfRange(a, from, a.length)) : null;
    }

    private static int page(String[] a, int i) {
        try {
            return a.length > i ? Math.max(1, Integer.parseInt(a[i])) : 1;
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private static long parseId(String s) {
        try {
            return Long.parseLong(s.replace("#", ""));
        } catch (NumberFormatException e) {
            throw new CompanyException("番号が読めません: " + s);
        }
    }

    // ------------------------------------------------------------------ 補完

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> subs = new ArrayList<>(SUBS);
            if (!plugin.settings().stockEnabled) {
                subs.removeAll(List.of("stock", "meeting", "group", "subsidiary", "fund", "market", "tob", "report", "offering"));
            }
            return filter(subs, args[0]);
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (args.length == 2) {
            return switch (sub) {
                case "create", "type" -> filter(List.of("個人", "法人"), args[1]);
                case "industry" -> filter(List.of("show", "name", "set", "preset"), args[1]);
                case "loan", "貸付" -> filter(List.of("list", "offer", "accept", "repay", "request", "requests", "reject", "cancel", "help"), args[1]);
                case "bank" -> filter(List.of("deposit", "withdraw", "log"), args[1]);
                case "vice" -> filter(List.of("add", "remove"), args[1]);
                case "invite", "kick", "rank", "transfer" -> null;
                default -> List.of();
            };
        }
        if ((sub.equals("loan") || sub.equals("貸付")) && args.length >= 4) {
            if (args[1].equalsIgnoreCase("request") && args.length == 5) return filter(List.of("元利均等", "利息のみ"), args[4]);
            if (args[1].equalsIgnoreCase("offer") && args.length == 7) return filter(List.of("利息のみ", "1", "4", "12"), args[6]);
            if (args[1].equalsIgnoreCase("offer") && args.length >= 5) return filter(List.of("保証人:", "担保:", "guarantor:", "collateral:"), args[args.length - 1]);
            return filter(List.of("-c"), args[args.length - 1]);
        }
        if (args.length == 3) {
            return switch (sub) {
                case "create" -> filter(new ArrayList<>(plugin.settings().industryPresets.keySet()), args[2]);
                case "industry" -> args[1].equalsIgnoreCase("set")
                        ? filter(List.of("shop", "vault", "buyback", "lease", "bank"), args[2])
                        : args[1].equalsIgnoreCase("preset") ? filter(new ArrayList<>(plugin.settings().industryPresets.keySet()), args[2])
                        : List.of();
                case "rank" -> filter(List.of("幹部", "平社員", "見習い"), args[2]);
                case "vice" -> null;
                default -> List.of();
            };
        }
        return List.of();
    }

    private static List<String> filter(List<String> options, String prefix) {
        List<String> out = new ArrayList<>();
        String p = prefix.toLowerCase(Locale.ROOT);
        for (String o : options) {
            if (o.toLowerCase(Locale.ROOT).startsWith(p)) {
                out.add(o);
            }
        }
        return out;
    }
}
