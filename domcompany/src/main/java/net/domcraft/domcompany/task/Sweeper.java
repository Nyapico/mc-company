package net.domcraft.domcompany.task;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.domcraft.domcompany.service.GovernanceService;
import net.domcraft.domcompany.service.GovernanceService.Payout;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * 定期処理。3台とも走るが、どの処理も会社の行・申請の行を押さえてから状態を読み直すので、
 * 同じものを2回実行しない（リーダー選出はしない）。
 */
public final class Sweeper {

    private final CompanyStorage st;
    private final GovernanceService gov;
    private final Logger log;

    public Sweeper(CompanyStorage st, GovernanceService gov, Logger log) {
        this.st = st;
        this.gov = gov;
        this.log = log;
    }

    /** 1回分を実行する。人へ渡すお金は返り値で返す（メインスレッドで Vault に入れる）。 */
    public List<Payout> runOnce(long now) throws SQLException {
        List<Payout> payouts = new ArrayList<>();
        for (long id : st.db.read(c -> st.duePendingIds(c, now))) {
            try {
                payouts.addAll(gov.executePending(id, now));
            } catch (SQLException | RuntimeException e) {
                log.log(Level.WARNING, "重大操作 #" + id + " の実行に失敗しました", e);
            }
        }
        for (long id : st.db.read(c -> st.companyIdsNotDissolved(c))) {
            try {
                gov.checkAbsence(id, now);
            } catch (SQLException | RuntimeException e) {
                log.log(Level.WARNING, "会社 #" + id + " の失踪判定に失敗しました", e);
            }
        }
        for (long id : st.db.read(c -> st.companyIdsFeeDue(c, now))) {
            try {
                payouts.addAll(gov.chargeFee(id, now));
            } catch (SQLException | RuntimeException e) {
                log.log(Level.WARNING, "会社 #" + id + " の維持費の徴収に失敗しました", e);
            }
        }
        st.db.tx(c -> st.deleteExpiredInvites(c, now));
        return payouts;
    }
}
