package com.hub.backend.modules.chat;

/**
 * 本轮文生图总张数预算。
 *
 * <p>创作设置 / 用户说的「画 4 张」表示<strong>整轮一共</strong>出这么多，不是每次
 * {@code generate_image} 都出满额。否则模型为「4 张不同风格」连调 4 次工具时，
 * 会变成 4×4=16 张。</p>
 *
 * <p>分配规则：单次调用拿光剩余；同批多次调用则均分剩余张数。</p>
 */
public final class ImageTurnBudget {

    private int remaining;

    public ImageTurnBudget(int total) {
        this.remaining = Math.max(0, total);
    }

    public int remaining() {
        return remaining;
    }

    /**
     * 为本批 {@code callCount} 次 {@code generate_image} 分配张数，并扣减预算。
     *
     * @return 长度等于 {@code callCount} 的数组；预算不足时后段为 0
     */
    public synchronized int[] allocate(int callCount) {
        if (callCount <= 0) {
            return new int[0];
        }
        int[] out = new int[callCount];
        int pool = remaining;
        if (pool <= 0) {
            return out;
        }
        if (callCount == 1) {
            out[0] = pool;
            remaining = 0;
            return out;
        }
        // 调用次数多于剩余：前 pool 次各 1 张，其余 0
        if (pool < callCount) {
            for (int i = 0; i < pool; i++) {
                out[i] = 1;
            }
            remaining = 0;
            return out;
        }
        int base = pool / callCount;
        int extra = pool % callCount;
        for (int i = 0; i < callCount; i++) {
            out[i] = base + (i < extra ? 1 : 0);
        }
        remaining = 0;
        return out;
    }
}
