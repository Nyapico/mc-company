package net.domcraft.domcompany.model;

import java.util.UUID;

/** members の1行に、players の名前と最終ログインを付けたもの。 */
public record Member(long companyId, UUID uuid, String name, Rank rank, long joinedAt, long lastSeen) {
}
