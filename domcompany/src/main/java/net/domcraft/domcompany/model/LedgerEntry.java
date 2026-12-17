package net.domcraft.domcompany.model;

import java.math.BigDecimal;
import java.util.UUID;

/** ledger の1行（表示用に操作者の名前を付けたもの）。 */
public record LedgerEntry(long id, long at, UUID actor, String actorName, LedgerKind kind,
                          BigDecimal amount, BigDecimal balanceAfter, String memo) {
}
