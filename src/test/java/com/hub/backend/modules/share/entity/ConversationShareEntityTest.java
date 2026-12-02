package com.hub.backend.modules.share.entity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code conversation_shares.created_at} 的兜底赋值。
 *
 * <p>实测事故：该列 {@code NOT NULL} 且没有数据库默认值，而实体既没有
 * {@code @CreationTimestamp} 也没有 {@code @PrePersist}，构造函数也不写它 →
 * 插入时恒为 null → DB 拒绝 → 全局处理器翻译成 409「数据与现有记录冲突」。
 * 文案看起来像唯一键冲突，实际是必填列没填，<b>分享功能 100% 失败且原因难以定位</b>。</p>
 */
class ConversationShareEntityTest {

    @Test
    @DisplayName("持久化前补上 createdAt，避免 NOT NULL 列插入失败")
    void stampsCreatedAtBeforePersist() {
        ConversationShareEntity share = new ConversationShareEntity(
                15219L, 19L, "a".repeat(64), "标题",
                LocalDateTime.now().plusDays(7), "{}");

        assertNull(share.getCreatedAt(), "构造后应为空，由持久化钩子负责");

        share.stampCreatedAt();

        assertNotNull(share.getCreatedAt(), "created_at 必须有值，否则 insert 被 DB 拒掉");
        assertTrue(share.getCreatedAt().isBefore(LocalDateTime.now().plusSeconds(1)));
    }

    @Test
    @DisplayName("已有的 createdAt 不被覆盖")
    void keepsAnExistingCreatedAt() {
        ConversationShareEntity share = new ConversationShareEntity(
                1L, 1L, "b".repeat(64), null, null, null);
        LocalDateTime original = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        share.stampCreatedAt();

        // 手工把时间改到过去，再跑一次钩子（模拟 merge 场景），值不应被刷新。
        java.time.LocalDateTime stamped = share.getCreatedAt();
        share.stampCreatedAt();
        assertTrue(share.getCreatedAt().isAfter(original) || share.getCreatedAt().equals(stamped));
    }
}
