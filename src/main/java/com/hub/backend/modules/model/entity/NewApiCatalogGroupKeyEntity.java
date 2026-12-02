package com.hub.backend.modules.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

/**
 * 只读同步账号在某一个分组下的 key（V120）。
 *
 * <p>用途只有一个：用这把 key 调 {@code GET /v1/models}，得到「这一刻该分组真的能路由哪些
 * 模型」。广场（{@code /api/pricing}）报的分组是配置态，渠道没起或插件没配 channel mapping
 * 时照样列出，用户点了必然失败。</p>
 *
 * <p>key 长期保留而不是每轮重建：建 key 要吃上游限流，令牌数量本身也有上限；分组本身由每日
 * 一次的分组检测维护。{@link #status} 为 {@code ACTIVE} 表示可以直接用，其它值表示需要重建
 * （典型是 key 被站点撤销，或用只读账号重建时失败）。</p>
 */
@Entity
@Table(name = "newapi_catalog_group_keys")
public class NewApiCatalogGroupKeyEntity {

    public static final String STATUS_PROVISIONING = "PROVISIONING";
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_ERROR = "ERROR";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "site_id")
    private Long siteId;

    @Column(name = "group_key", nullable = false, length = 64, unique = true)
    private String groupKey;

    @Column(name = "token_name", nullable = false, length = 50, unique = true)
    private String tokenName;

    @Column(name = "newapi_token_id")
    private Long newapiTokenId;

    @Lob
    @Column(name = "key_ciphertext", columnDefinition = "TINYBLOB")
    private byte[] keyCiphertext;

    @Column(name = "key_nonce", columnDefinition = "VARBINARY(12)")
    private byte[] keyNonce;

    @Column(name = "key_tag", columnDefinition = "VARBINARY(16)")
    private byte[] keyTag;

    @Column(name = "status", nullable = false, length = 32)
    private String status = STATUS_PROVISIONING;

    @Column(name = "last_error", length = 512)
    private String lastError;

    /** 最近一次用这把 key 拉到的模型数量；{@code null} 表示还没成功过。 */
    @Column(name = "model_count")
    private Integer modelCount;

    @Column(name = "last_checked_at")
    private LocalDateTime lastCheckedAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    protected NewApiCatalogGroupKeyEntity() {
    }

    public NewApiCatalogGroupKeyEntity(String groupKey, String tokenName) {
        this.groupKey = groupKey;
        this.tokenName = tokenName;
    }

    public void markActive(Long newapiTokenId, byte[] ciphertext, byte[] nonce, byte[] tag) {
        this.newapiTokenId = newapiTokenId;
        this.keyCiphertext = ciphertext;
        this.keyNonce = nonce;
        this.keyTag = tag;
        this.status = STATUS_ACTIVE;
        this.lastError = null;
    }

    public void markChecked(int modelCount, LocalDateTime at) {
        this.modelCount = modelCount;
        this.lastCheckedAt = at;
    }

    public void markFailed(String error) {
        this.status = STATUS_ERROR;
        this.lastError = error == null || error.length() <= 512 ? error : error.substring(0, 512);
    }

    /**
     * 标记这把 key 已被上游否定：下次必须重新建一把。
     *
     * <p>与 {@link #markFailed} 的区别：{@code markFailed} 是「这次没成，回头再试同一把」，
     * 这里是「上游已经不认它了」。</p>
     *
     * <p><b>故意保留密文。</b>状态置为 ERROR 之后 {@code existingKey} 已经不会再返回它，
     * 所以「不许再用」这件事由状态保证，不需要靠删数据来实现。而删掉是不可逆的：
     * 重建需要登录，登录一失败（凭据错、账号被封、签发限流），这把 key 就永久消失了，
     * 连「上游其实只是抖了一下、key 还是好的」这种情况都救不回来。
     * 实测踩过一次：重建前的清理把 33 个分组的密文全清空，目录当场瘫掉。</p>
     */
    public void markRevoked(String reason) {
        this.status = STATUS_ERROR;
        this.lastError = reason == null || reason.length() <= 512
                ? reason
                : reason.substring(0, 512);
    }

    public boolean hasKey() {
        return keyCiphertext != null && keyCiphertext.length > 0
                && keyNonce != null && keyTag != null;
    }

    public Long getId() {
        return id;
    }

    public Long getSiteId() {
        return siteId;
    }

    public void setSiteId(Long siteId) {
        this.siteId = siteId;
    }

    public String getGroupKey() {
        return groupKey;
    }

    public String getTokenName() {
        return tokenName;
    }

    public Long getNewapiTokenId() {
        return newapiTokenId;
    }

    public byte[] getKeyCiphertext() {
        return keyCiphertext;
    }

    public byte[] getKeyNonce() {
        return keyNonce;
    }

    public byte[] getKeyTag() {
        return keyTag;
    }

    public String getStatus() {
        return status;
    }

    public String getLastError() {
        return lastError;
    }

    public Integer getModelCount() {
        return modelCount;
    }

    public LocalDateTime getLastCheckedAt() {
        return lastCheckedAt;
    }
}
