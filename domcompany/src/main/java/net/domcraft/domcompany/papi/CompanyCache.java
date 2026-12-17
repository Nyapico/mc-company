package net.domcraft.domcompany.papi;

import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * プレースホルダ用の写し。PAPI はメインスレッドから毎 tick のように呼ばれるので DB を読ませない。
 * オンラインの人の分だけを非同期で定期的に読み直す。
 */
public final class CompanyCache {

    public record Snapshot(String name, String tag, String rank, String type, String industry, int level, int count) {
        static final Snapshot EMPTY = new Snapshot("", "", "", "", "", 0, 0);
    }

    private volatile CompanyStorage st;
    private final Map<UUID, Snapshot> map = new ConcurrentHashMap<>();

    public CompanyCache(CompanyStorage st) {
        this.st = st;
    }

    /** 設定の読み直しで DB を作り直したとき、写しは残したまま読み先だけ替える。 */
    public void use(CompanyStorage st) {
        this.st = st;
    }

    public Snapshot get(UUID uuid) {
        return map.getOrDefault(uuid, Snapshot.EMPTY);
    }

    public void forget(UUID uuid) {
        map.remove(uuid);
    }

    /** 非同期スレッドから呼ぶ。 */
    public void refresh(Collection<UUID> uuids) throws SQLException {
        st.db.read(c -> {
            for (UUID u : uuids) {
                List<Company> mine = st.companiesOf(c, u);
                if (mine.isEmpty()) {
                    map.put(u, Snapshot.EMPTY);
                    continue;
                }
                CompanyStorage.PlayerRow p = st.player(c, u, false);
                Company co = mine.get(0);
                if (p != null && p.activeCompany() != null) {
                    for (Company m : mine) {
                        if (m.id() == p.activeCompany()) {
                            co = m;
                        }
                    }
                }
                Member me = st.member(c, co.id(), u);
                String rank = me == null ? "" : st.rankSettings(c, co.id()).get(me.rank()).displayName();
                map.put(u, new Snapshot(co.name(), co.tag(), rank, co.type().label(), co.industry().label(),
                        co.level(), mine.size()));
            }
            return null;
        });
    }
}
