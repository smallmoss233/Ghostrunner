package ghostrunner.handler;

import ghostrunner.config.GhostrunnerConfig;
import ghostrunner.network.GhostrunnerNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * 主动弹反（攻击键把飞行中的箭弹回视线方向）。
 */
public final class ParryHandler {
    private ParryHandler() {}

    private static final CooldownTracker COOLDOWNS = new CooldownTracker();

    public static void tickCooldowns() {
        COOLDOWNS.tickAll();
    }

    public static boolean tryParry(ServerPlayer player) {
        if (!player.getMainHandItem().is(ItemTags.SWORDS)) return false; // 弹反要持剑
        if (COOLDOWNS.isOnCooldown(player.getUUID())) return false;

        AbstractArrow target = findParryTarget(player);
        if (target == null) return false;

        deflect(player, target, player.getViewVector(1.0F).normalize());
        playSuccessFeedback(player);
        COOLDOWNS.set(player.getUUID(), CooldownTracker.ticks(GhostrunnerConfig.PARRY_COOLDOWN));
        return true;
    }

    /**
     * 把弹射物弹向 direction，并把归属改成 player。
     * <p>主动弹反与完美格挡远程共用这一份逻辑。
     * <p><b>注意</b>：{@code lerpMotion} 默认只是 {@code setDeltaMovement} 的别名，
     * 是否清 {@code inGround} 取决于 AbstractArrow 有没有覆写；低速箭已被目标搜索过滤，实际影响不大。
     */
    public static void deflect(ServerPlayer player, AbstractArrow arrow, Vec3 direction) {
        double speed = Math.max(
                arrow.getDeltaMovement().length() * GhostrunnerConfig.PARRY_REFLECT_MULTIPLIER,
                GhostrunnerConfig.PARRY_MIN_REFLECT_SPEED);
        arrow.setOwner(player); // 归属改成弹反者：击杀才算他的，getOwner 判定也对
        arrow.lerpMotion(direction.scale(speed));
        arrow.fallDistance = 0;
        MotionSync.syncMotionToTracking(arrow);
    }

    // ---------------- 目标搜索（不变） ----------------

    private static AbstractArrow findParryTarget(ServerPlayer player) {
        ServerLevel level = (ServerLevel) player.level();
        Vec3 eyePos = player.getEyePosition();
        Vec3 look = player.getViewVector(1.0F).normalize();
        double range = GhostrunnerConfig.PARRY_RANGE;
        AABB searchBox = new AABB(
                eyePos.x - range, eyePos.y - range, eyePos.z - range,
                eyePos.x + range, eyePos.y + range, eyePos.z + range);

        List<AbstractArrow> candidates = level.getEntitiesOfClass(AbstractArrow.class, searchBox);
        AbstractArrow best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (AbstractArrow arrow : candidates) {
            if (arrow.isRemoved()) continue;
            if (!isValidTarget(player, eyePos, look, arrow)) continue;
            double distSq = arrow.position().distanceToSqr(eyePos);
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                best = arrow;
            }
        }
        return best;
    }

    private static boolean isValidTarget(ServerPlayer player, Vec3 eyePos, Vec3 look, AbstractArrow arrow) {
        Vec3 toArrow = arrow.position().subtract(eyePos);
        double distSq = toArrow.lengthSqr();
        double rangeSq = GhostrunnerConfig.PARRY_RANGE * GhostrunnerConfig.PARRY_RANGE;
        if (distSq > rangeSq) return false;
        if (distSq < GhostrunnerConfig.VEC_EPSILON_SQ) return true;

        Vec3 toArrowDir = toArrow.normalize();
        if (toArrowDir.dot(look) < GhostrunnerConfig.PARRY_CONE_DOT) return false;

        Vec3 arrowVel = arrow.getDeltaMovement();
        double arrowSpeedSq = arrowVel.lengthSqr();
        double minSpeedSq = GhostrunnerConfig.PARRY_MIN_TARGET_SPEED * GhostrunnerConfig.PARRY_MIN_TARGET_SPEED;
        if (arrowSpeedSq < minSpeedSq) return false;

        Vec3 arrowVelDir = arrowVel.normalize();
        Vec3 arrowToPlayer = player.position().subtract(arrow.position());
        if (arrowToPlayer.lengthSqr() < GhostrunnerConfig.VEC_EPSILON_SQ) return true;
        return arrowVelDir.dot(arrowToPlayer.normalize()) >= GhostrunnerConfig.PARRY_INCOMING_DOT;
    }

    private static void playSuccessFeedback(ServerPlayer player) {
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.PLAYERS, 1.0f, 1.5f);
        ServerPlayNetworking.send(player, new GhostrunnerNetworking.NoticePayload(
                GhostrunnerNetworking.NoticePayload.Notice.PARRY_SUCCESS));
    }
}