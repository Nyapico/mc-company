package net.domcraft.domcompany.model;

/**
 * 会社の状態。運営の業務停止は状態ではなく companies.suspended_until で持つ
 * （休眠中に業務停止を重ねても、期限で外れたときに休眠へ戻せるように）。
 */
public enum CompanyStatus {
    ACTIVE("営業中"),
    DORMANT("休眠"),
    DISSOLVED("解散済み");

    private final String label;

    CompanyStatus(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
