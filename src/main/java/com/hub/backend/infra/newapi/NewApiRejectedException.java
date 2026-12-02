package com.hub.backend.infra.newapi;

import com.hub.backend.common.exception.LlmInvocationException;

/**
 * New API answered HTTP 200 but refused the operation in the body ({@code success: false}).
 *
 * <p>It deserves its own type because that refusal carries a business meaning — bad credentials, a
 * duplicate username, a banned account — while an unparseable body or a 5xx carries none. Collapsing
 * both into "the upstream failed" is how a wrong password stops being recognisable as a wrong
 * password: {@code /api/user/login} answers 200 for bad credentials, so without this distinction a
 * rejected password looks exactly like a gateway outage.</p>
 *
 * <p><b>业务码要留住。</b>同一个 {@code success:false} 里有完全不同的原因，而且它们要求的处置
 * 相反：{@code AUTH_SESSION_ISSUANCE_LIMIT}（登录太频繁）应当退避等待，
 * {@code AUTH_SESSION_LIMIT}（会话数满了）需要人工去后台清理。只把正文塞进 message 再统一当
 * 「认证失败」处理，就会把前者报成后者——实测踩过，运维照着提示清完会话依然报错。</p>
 */
public class NewApiRejectedException extends LlmInvocationException {

    /** 上游业务码，例如 {@code AUTH_SESSION_ISSUANCE_LIMIT}；没有时为 {@code null}。 */
    private final String businessCode;

    public NewApiRejectedException(String message) {
        this(message, null);
    }

    public NewApiRejectedException(String message, String businessCode) {
        super(message);
        this.businessCode = businessCode == null || businessCode.isBlank()
                ? null
                : businessCode.strip();
    }

    public String businessCode() {
        return businessCode;
    }
}
