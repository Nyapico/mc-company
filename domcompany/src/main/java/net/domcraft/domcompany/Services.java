package net.domcraft.domcompany;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import net.domcraft.domcompany.service.AdminService;
import net.domcraft.domcompany.service.BankService;
import net.domcraft.domcompany.service.BuybackService;
import net.domcraft.domcompany.service.ChatService;
import net.domcraft.domcompany.service.OpsService;
import net.domcraft.domcompany.service.CompanyService;
import net.domcraft.domcompany.service.FinanceService;
import net.domcraft.domcompany.service.GovernanceService;
import net.domcraft.domcompany.service.GroupService;
import net.domcraft.domcompany.service.MarketService;
import net.domcraft.domcompany.service.MeetingService;
import net.domcraft.domcompany.service.PayrollService;
import net.domcraft.domcompany.service.ShopService;
import net.domcraft.domcompany.service.StockService;
import net.domcraft.domcompany.service.VaultService;
import net.domcraft.domcompany.storage.CompanyStorage;
import net.domcraft.domcompany.task.Sweeper;

/**
 * サービス一式の組み立て。本番（{@link DomCompanyPlugin}）と自己試験（{@link SelfTest}）で同じものを使う
 * （清算の片づけ・重大操作の実行先・残余財産の分け方の登録漏れを試験で見逃さないため）。
 */
public final class Services {

    public final Settings settings;
    public final CompanyStorage storage;
    public final GovernanceService governance;
    public final CompanyService companies;
    public final BankService bank;
    public final AdminService admin;
    public final Sweeper sweeper;
    public final VaultService vault;
    public final BuybackService buyback;
    public final ShopService shop;
    public final PayrollService payroll;
    public final ChatService chat;
    public final StockService stocks;
    public final GroupService group;
    public final MeetingService meetings;
    public final MarketService market;
    public final FinanceService finance;
    public final OpsService ops;
    public final net.domcraft.domcompany.service.LandService land;
    public final List<DomCompanyPlugin.SweepTask> sweepTasks = new ArrayList<>();

    public Services(Settings s, CompanyStorage st, Logger log) {
        settings = s;
        storage = st;
        governance = new GovernanceService(s, st);
        companies = new CompanyService(s, st, governance);
        bank = new BankService(s, st, companies, governance);
        admin = new AdminService(s, st, governance, companies);
        sweeper = new Sweeper(st, governance, log);
        vault = new VaultService(s, st, companies);
        buyback = new BuybackService(s, st, companies, vault);
        shop = new ShopService(s, st, companies);
        payroll = new PayrollService(s, st, companies, governance);
        chat = new ChatService(s, st, companies);
        governance.addLiquidationHook((c, co, now, payouts) -> vault.addClaim(c, co, now));
        stocks = new StockService(s, st, companies, governance);
        companies.setStocks(stocks);
        group = new GroupService(s, st, companies, governance, stocks);
        meetings = new MeetingService(s, st, companies, governance, stocks);
        market = new MarketService(s, st, companies, governance, stocks, group);
        // 清算の片づけは登録順に走る。預金者への返済は最後の分配の直前で足りる（どの片づけもお金を会社に残すだけ）
        finance = new FinanceService(s, st, companies, governance, stocks);
        ops = new OpsService(s, st);
        if (s.stockEnabled) {
            sweepTasks.add(stocks::expireOffers);
            sweepTasks.add(meetings::closeDue);
            sweepTasks.add(market::expireDayOrders);
            sweepTasks.add(market::settleTobs);
            sweepTasks.add(market::checkListings);
            sweepTasks.add(market::makeReports);
        }
        sweepTasks.add(finance::payInterest);
        sweepTasks.add(finance::expireOffers);
        sweepTasks.add(ops::cleanup);
        land = new net.domcraft.domcompany.service.LandService(s, st, companies, governance);
        sweepTasks.add(land::sweep);
    }
}
