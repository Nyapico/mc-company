package net.domcraft.domcompany.service;

/** プレイヤーにそのまま見せる理由つきの失敗。トランザクション内で投げるとロールバックされる。 */
public final class CompanyException extends RuntimeException {
    public CompanyException(String message) {
        super(message, null, false, false);
    }
}
