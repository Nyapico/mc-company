package net.domcraft.domcompany.service;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * 会社チャット。3台に配るために DB を置き場にする（domchat には他から足す口が無いため）。
 * 各台が1秒ごとに新しい行を読み、この台にいる社員に出す。行は retention-hours で消す。
 */
public final class ChatService {

    public record Message(long id, long companyId, String tag, UUID uuid, String name, String text) {
    }

    /** 新しい発言と、会社ごとの社員。 */
    public record Batch(List<Message> messages, Map<Long, Set<UUID>> members, long lastId) {
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final CompanyService companies;
    private final String table;

    public ChatService(Settings settings, CompanyStorage st, CompanyService companies) {
        this.settings = settings;
        this.st = st;
        this.companies = companies;
        this.table = st.prefix + "chat";
    }

    public String send(UUID uuid, String name, String tag, String text, long now) throws SQLException {
        String t = CompanyStorage.trim(text.replace("§", ""), 256);
        return st.db.tx(c -> {
            CompanyService.Ctx x = companies.ctx(c, uuid, tag, false);
            st.exec(c, "INSERT INTO " + table + " (company_id, at, uuid, name, text) VALUES (?, ?, ?, ?, ?)",
                    x.co().id(), now, uuid, name, t);
            return x.co().tag();
        });
    }

    public long lastId() throws SQLException {
        Long n = st.db.read(c -> st.one(c, "SELECT COALESCE(MAX(id), 0) FROM " + table, rs -> rs.getLong(1)));
        return n == null ? 0 : n;
    }

    public Batch poll(long afterId) throws SQLException {
        return st.db.read(c -> {
            List<Message> ms = st.list(c, "SELECT ch.*, co.tag FROM " + table + " ch JOIN " + st.companies + " co ON co.id = ch.company_id"
                            + " WHERE ch.id > ? ORDER BY ch.id LIMIT 200",
                    rs -> new Message(rs.getLong("id"), rs.getLong("company_id"), rs.getString("tag"),
                            UUID.fromString(rs.getString("uuid")), rs.getString("name"), rs.getString("text")), afterId);
            Map<Long, Set<UUID>> members = new HashMap<>();
            long last = afterId;
            for (Message m : ms) {
                last = Math.max(last, m.id());
                if (!members.containsKey(m.companyId())) {
                    members.put(m.companyId(), new HashSet<>(st.list(c, "SELECT uuid FROM " + st.members + " WHERE company_id = ?",
                            rs -> UUID.fromString(rs.getString(1)), m.companyId())));
                }
            }
            return new Batch(ms, members, last);
        });
    }

    public void cleanup(long now) throws SQLException {
        st.db.tx(c -> st.exec(c, "DELETE FROM " + table + " WHERE at < ?", now - settings.chatRetentionHours * Settings.HOUR));
    }

    static List<String> none() {
        return new ArrayList<>();
    }
}
