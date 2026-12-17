package net.domcraft.domcompany.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;

/** companies の1行。時刻はすべてエポックミリ秒。 */
public record Company(
        long id,
        String name,
        String tag,
        CompanyType type,
        Industry industry,
        Long industryChangedAt,
        int level,
        BigDecimal balance,
        BigDecimal capital,
        BigDecimal depositsTotal,
        CompanyStatus status,
        Long suspendedUntil,
        UUID actingUuid,
        long nextFeeAt,
        int unpaidCount,
        long createdAt,
        Long dissolvedAt,
        long sharesIssued,
        long sharesAuthorized,
        boolean listed,
        BigDecimal depositRate,
        int payrollStreak) {

    /** 会社が自由に使える額 = 残高 − 預金残高 × 保全割合。 */
    public BigDecimal free(BigDecimal reserveRatio) {
        BigDecimal locked = depositsTotal.multiply(reserveRatio).setScale(2, RoundingMode.UP);
        return balance.subtract(locked).max(BigDecimal.ZERO);
    }

    public boolean suspended(long now) {
        return suspendedUntil != null && suspendedUntil > now;
    }

    public boolean dissolved() {
        return status == CompanyStatus.DISSOLVED;
    }

    public boolean isCorporation() {
        return type == CompanyType.CORPORATION;
    }

    public Holder asHolder() {
        return Holder.company(id);
    }

    public String display() {
        return "[" + tag + "] " + name;
    }
}
