package ghostrunner.handler;

import ghostrunner.api.GhostrunnerPlayer;
import ghostrunner.config.GhostrunnerConfig;
import ghostrunner.data.GhostrunnerData;
import ghostrunner.network.GhostrunnerNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/**
 * 冲刺。
 * <p><b>新时序</b>：速度窗口内不再衰减，而是把水平速度拉回 DASH_SPEED（保持冲刺速度），
 * 窗口结束一次性交还控制权。保持逻辑见 {@code GhostrunnerTickHandler#tickDashDecay}。
 */
public final class DashHandler {
    private DashHandler() {}

    private static final CooldownTracker COOLDOWNS = new CooldownTracker();

    public static void tickCooldowns() {
        COOLDOWNS.tickAll();
    }

    public static boolean isOnCooldown(Player player) {
        return COOLDOWNS.isOnCooldown(player.getUUID());
    }

    public static void tryDash(ServerPlayer player, boolean forward, boolean back, boolean left, boolean right) {
        if (!player.getMainHandItem().is(ItemTags.SWORDS)) return; // 冲刺要持剑
        if (isOnCooldown(player)) return;
        if (player.isInWater() || player.isInLava()) return;
        if (player.isFallFlying()) return;
        if (player.isShiftKeyDown()) return;

        GhostrunnerPlayer gr = GhostrunnerPlayer.of(player);
        GhostrunnerData data = gr.ghostrunner$data();
        boolean inAir = !player.onGround() && !WallRunHandler.hasGroundBelow(player);
        if (inAir && data.airDashUsed) return;
        if (data.stamina < GhostrunnerConfig.STAMINA_PER_DASH) return;

        Vec3 direction = computeDashDirection(player, forward, back, left, right);
        if (direction == null) return;

        data.wallRunCooldown = 0;
        data.dashWindowTicks = GhostrunnerConfig.DASH_WALL_WINDOW_TICKS;
        data.dashDirection = direction.normalize();

        if (data.wallRunning) {
            gr.ghostrunner$jumpOffWall();
        }

        MotionSync.setAndSync(player,
                direction.x * GhostrunnerConfig.DASH_SPEED,
                GhostrunnerConfig.DASH_UPWARD,
                direction.z * GhostrunnerConfig.DASH_SPEED);
        player.fallDistance = 0;

        player.level().playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.PLAYER_ATTACK_SWEEP, SoundSource.PLAYERS, 0.8f, 1.2f);

        data.dashDecayTicks = GhostrunnerConfig.DASH_DECAY_TICKS; // 语义变了：这是"保持窗口"
        data.stamina = Math.max(0f, data.stamina - GhostrunnerConfig.STAMINA_PER_DASH);
        if (inAir) data.airDashUsed = true;

        COOLDOWNS.set(player.getUUID(), CooldownTracker.ticks(GhostrunnerConfig.DASH_COOLDOWN));

        ServerPlayNetworking.send(player, new GhostrunnerNetworking.NoticePayload(
                GhostrunnerNetworking.NoticePayload.Notice.DASH_SUCCESS));
    }

    // ---- 方向计算（不变） ----

    public static Vec3 computeDashDirection(Player player, boolean forward, boolean back, boolean left, boolean right) {
        Vec3 look = player.getViewVector(1.0F);
        Vec3 lookHoriz = new Vec3(look.x, 0, look.z);
        if (lookHoriz.lengthSqr() < GhostrunnerConfig.VEC_EPSILON_SQ) return null;
        lookHoriz = lookHoriz.normalize();
        if (!forward && !back && !left && !right) return lookHoriz;

        Vec3 result = accumulateHorizontal(lookHoriz, forward, back, left, right);
        if (result.lengthSqr() < GhostrunnerConfig.VEC_EPSILON_SQ) return lookHoriz;
        return result.normalize();
    }

    public static Vec3 computeAimFromInput(Player player, boolean forward, boolean back, boolean left, boolean right) {
        Vec3 look = player.getViewVector(1.0F);
        if (!forward && !back && !left && !right) return look.normalize();

        Vec3 lookHoriz = new Vec3(look.x, 0, look.z).normalize();
        Vec3 result = accumulateHorizontal(lookHoriz, forward, back, left, right);
        if (result.lengthSqr() < GhostrunnerConfig.VEC_EPSILON_SQ) return look.normalize();
        return new Vec3(result.x, look.y, result.z).normalize();
    }

    private static Vec3 accumulateHorizontal(Vec3 lookHoriz, boolean forward, boolean back, boolean left, boolean right) {
        Vec3 rightVec = new Vec3(-lookHoriz.z, 0, lookHoriz.x);
        double dx = 0, dz = 0;
        if (forward) { dx += lookHoriz.x; dz += lookHoriz.z; }
        if (back) { dx -= lookHoriz.x; dz -= lookHoriz.z; }
        if (right) { dx += rightVec.x; dz += rightVec.z; }
        if (left) { dx -= rightVec.x; dz -= rightVec.z; }
        return new Vec3(dx, 0, dz);
    }
}