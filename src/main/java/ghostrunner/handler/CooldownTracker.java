package ghostrunner.handler;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 通用冷却追踪器。记录"何时可用"的时间戳（墙钟毫秒）。
 * <p>不用 tick：子弹时间把服务器降到 2 TPS 时，tick 计数的冷却会被拉长 10 倍。
 */
public final class CooldownTracker {

    private final Map<UUID, Long> readyAtMs = new HashMap<>();

    /** 配置仍用 tick 单位，这里换算（1 tick = 50ms）。 */
    public static long ticks(int ticks) {
        return ticks * 50L;
    }

    /** 清理过期条目。 */
    public void tickAll() {
        long now = System.currentTimeMillis();
        readyAtMs.values().removeIf(t -> t <= now);
    }

    public boolean isOnCooldown(UUID id) {
        Long t = readyAtMs.get(id);
        return t != null && t > System.currentTimeMillis();
    }

    public void set(UUID id, long durationMs) {
        readyAtMs.put(id, System.currentTimeMillis() + durationMs);
    }
}