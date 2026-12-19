package ghostrunner.handler;

import ghostrunner.config.GhostrunnerConfig;
import ghostrunner.data.GhostrunnerData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * 子弹时间管理：谁在子弹时间里 + 这一 tick 世界跑不跑 + 子弹时间低重力。
 * <p>不碰 tickRateManager——主循环保持 20 TPS，网络包 20 Hz 处理；
 * 世界逻辑按 {@link #WORLD_TICK_DIVISOR} 分频，等效原 2 TPS 观感。
 * <p>分频判定由 {@code BulletTimeTickGateMixin}（MinecraftServer#tickServer HEAD）调用。
 */
public final class BulletTimeManager {
    private BulletTimeManager() {}

    /** 常规速率，仅用于启动/关服兜底复位。 */
    public static final float NORMAL_RATE = 20.0F;

    /** 世界分频：每 10 个循环 tick 只跑 1 个世界 tick = 原 2 TPS 观感。 */
    public static final int WORLD_TICK_DIVISOR = 10;

    private static final Set<UUID> ACTIVE = new HashSet<>();
    private static int loopCounter = 0;

    public static boolean anyActive() {
        return !ACTIVE.isEmpty();
    }

    /**
     * 每个服务器循环 tick 调一次（mixin 在 tickServer HEAD）。
     *
     * @return true = 这一 tick 照常跑世界；false = 跳过世界（网络不受影响）
     */
    public static boolean shouldRunWorldTick() {
        if (ACTIVE.isEmpty()) {
            loopCounter = 0;
            return true;
        }
        loopCounter = (loopCounter + 1) % WORLD_TICK_DIVISOR;
        return loopCounter == 0;
    }

    public static void enter(Player player) {
        if (player == null) return;
        ACTIVE.add(player.getUUID());
        loopCounter = WORLD_TICK_DIVISOR - 1; // 进入后第一个 tick 立刻跑世界，随后减速
    }

    public static void exit(Player player) {
        if (player == null) return;
        ACTIVE.remove(player.getUUID());
        loopCounter = 0;
    }

    /**
     * 子弹时间低重力：把重力属性基准值缩到 {@code BT_GRAVITY_SCALE}，退出时还原。
     * <p>属性会自动同步给客户端，客户端本地物理的重力也跟着变小——
     * 光靠服务端 2 Hz 的 MotionSync 压不住客户端 20 TPS 的重力，必须动属性。
     * <p>幂等，靠 {@code data.btGravityScaled} 防重复缩放。
     */
    public static void applyGravityScale(Player player, GhostrunnerData data, boolean on) {
        if (!(player instanceof LivingEntity living)) return;
        AttributeInstance gravity = living.getAttribute(Attributes.GRAVITY);
        if (gravity == null) return;
        if (on == data.btGravityScaled) return;
        double base = gravity.getBaseValue();
        gravity.setBaseValue(on ? base * GhostrunnerConfig.BT_GRAVITY_SCALE
                : base / GhostrunnerConfig.BT_GRAVITY_SCALE);
        data.btGravityScaled = on;
    }

    public static void onServerStopping(MinecraftServer server) {
        ACTIVE.clear();
        loopCounter = 0;
        server.tickRateManager().setTickRate(NORMAL_RATE);
    }
}