package net.domcraft.domcompany.loan;

import java.math.BigDecimal;
import java.util.UUID;

public record LoanTerms(long lender, String borrowerKey, BigDecimal principal, BigDecimal ratePct,
                        int intervalDays, Integer periods, RepayMode mode, UUID guarantor, BigDecimal collateral) {
}
