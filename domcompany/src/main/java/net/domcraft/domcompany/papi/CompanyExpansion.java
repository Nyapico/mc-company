package net.domcraft.domcompany.papi;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;

/**
 * %domcompany_name% %domcompany_tag% %domcompany_rank% %domcompany_type% %domcompany_industry%
 * %domcompany_level% %domcompany_count%（いずれも操作対象の会社。所属なしなら空文字・0）
 */
public final class CompanyExpansion extends PlaceholderExpansion {

    private final CompanyCache cache;
    private final String version;

    public CompanyExpansion(CompanyCache cache, String version) {
        this.cache = cache;
        this.version = version;
    }

    @Override
    public String getIdentifier() {
        return "domcompany";
    }

    @Override
    public String getAuthor() {
        return "domcraft";
    }

    @Override
    public String getVersion() {
        return version;
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        if (player == null) {
            return "";
        }
        CompanyCache.Snapshot s = cache.get(player.getUniqueId());
        return switch (params.toLowerCase()) {
            case "name" -> s.name();
            case "tag" -> s.tag();
            case "rank" -> s.rank();
            case "type" -> s.type();
            case "industry" -> s.industry();
            case "level" -> s.level() == 0 ? "" : String.valueOf(s.level());
            case "count" -> String.valueOf(s.count());
            default -> null;
        };
    }
}
