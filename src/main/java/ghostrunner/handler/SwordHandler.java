package ghostrunner.handler;

import ghostrunner.api.GhostrunnerPlayer;
import ghostrunner.config.GhostrunnerConfig;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 范围挥砍。
 * <p>3D 视线坐标系（前 / 侧 / 上）做 AABB 判定，支持"掠过斩"。
 * <p>判定顺序：
 * <ol>
 * <li>服务端冷却：防连点/自动连点器刷伤害</li>
 * <li>世界坐标过滤：最近点 + 中心点双判定（贴脸、大体型不漏判）</li>
 * <li>视线遮挡：不能隔墙砍</li>
 * <li>格挡：目标举盾面向攻击者时格挡成功 → 攻击者被弹开</li>
 * <li>伤害：走 {@code hurtServer}，被 {@code LivingEntityDamageMixin} 放大为一击必杀</li>
 * </ol>
 * <p>返回是否命中，调用方可据此做后续反馈。
 */
public final class SwordHandler {

    private SwordHandler() {}

    // ================================================================
    // 冷却
    // ================================================================
    /** 每玩家的上次挥砍时间戳——服务端权威的挥砍冷却。 */
    private static final Map<UUID, Long> SWING_COOLDOWNS = new HashMap<>();

    /**
     * 尝试消耗一次挥砍。冷却中返回 false。
     * 冷却 &lt;= 0 视为关闭（总是可挥）。
     */
    private static boolean tryConsumeCooldown(ServerPlayer player) {
        long now = System.currentTimeMillis();
        UUID id = player.getUUID();
        long cooldown = GhostrunnerConfig.SWORD_SWING_COOLDOWN_MS;
        if (cooldown > 0L) {
            Long last = SWING_COOLDOWNS.get(id);
            if (last != null && now - last < cooldown) {
                return false;
            }
            SWING_COOLDOWNS.put(id, now);
            // 顺手清理过期条目，防内存累积
            if (SWING_COOLDOWNS.size() > 128) {
                long cutoff = now - 60_000L;
                SWING_COOLDOWNS.values().removeIf(t -> t < cutoff);
            }
        }
        return true;
    }

    // ================================================================
    // 主入口
    // ================================================================

    /**
     * 执行一次范围挥砍。
     *
     * @return 是否命中了至少一个目标（被格挡不算命中）
     */
    public static boolean performSwing(ServerPlayer player) {
        // 持剑判定
        ItemStack mainHand = player.getMainHandItem();
        if (!mainHand.is(ItemTags.SWORDS)) return false;

        // 幽灵行者判定（防御性，调用方通常已检查）
        if (!GhostrunnerPlayer.isGhostrunner(player)) return false;

        // 服务端冷却：连点只按节奏结算
        if (!tryConsumeCooldown(player)) return false;

        ServerLevel level = player.level();
        Vec3 eyePos = player.getEyePosition();
        Vec3 look = player.getViewVector(1.0F).normalize();

        // 视线坐标系
        Vec3 worldUp = new Vec3(0, 1, 0);
        Vec3 right = look.cross(worldUp);
        if (right.lengthSqr() < GhostrunnerConfig.VEC_EPSILON_SQ) {
            // 视线朝正上/正下时 cross 退化，用固定右向量
            right = new Vec3(-1, 0, 0);
        }
        right = right.normalize();
        Vec3 up = right.cross(look).normalize();

        // 搜索范围候选 AABB
        AABB searchBox = player.getBoundingBox().inflate(
                GhostrunnerConfig.SWORD_SEARCH_RADIUS,
                GhostrunnerConfig.SWORD_SEARCH_RADIUS,
                GhostrunnerConfig.SWORD_SEARCH_RADIUS);
        List<Entity> candidates = level.getEntities(player, searchBox);

        DamageSource source = player.damageSources().playerAttack(player);
        int hits = 0;

        for (Entity entity : candidates) {
            if (!(entity instanceof LivingEntity living)) continue;
            if (living.isDeadOrDying() || living.isSpectator()) continue;

            // ---- 范围判定：最近点 + 中心点双判定，贴脸/大体型不漏判 ----
            AABB box = living.getBoundingBox();
            Vec3 closest = closestPointOnBox(box, eyePos);
            Vec3 hitPoint = closest;
            if (!isInSwingRange(closest.subtract(eyePos), look, right, up)) {
                Vec3 center = box.getCenter();
                if (isInSwingRange(center.subtract(eyePos), look, right, up)) {
                    hitPoint = center;
                } else {
                    continue;
                }
            }

            // ---- 视线遮挡：隔墙不砍 ----
            if (isOccluded(level, player, eyePos, hitPoint)) continue;

            // ---- 格挡判定 ----
            if (tryBlockedByTarget(player, living, look)) continue;

            // ---- 造成伤害 ----
            if (living.hurtServer(level, source, GhostrunnerConfig.SWORD_BASE_DAMAGE)) {
                hits++;
            }
        }

        // 声音反馈：命中播横扫声，落空播轻风声
        if (hits > 0) {
            level.playSound(null, player.getX(), player.getY(), player.getZ(),
                    SoundEvents.PLAYER_ATTACK_SWEEP, SoundSource.PLAYERS, 0.8f, 1.0f);
        } else {
            level.playSound(null, player.getX(), player.getY(), player.getZ(),
                    SoundEvents.PLAYER_ATTACK_SWEEP, SoundSource.PLAYERS, 0.25f, 1.25f);
        }
        return hits > 0;
    }

    // ================================================================
    // 范围判定
    // ================================================================

    /**
     * 视线坐标系下的范围判定。三轴独立阈值。
     */
    private static boolean isInSwingRange(Vec3 toTarget, Vec3 look, Vec3 right, Vec3 up) {
        double fwd = toTarget.dot(look);
        double side = toTarget.dot(right);
        double vert = toTarget.dot(up);
        if (fwd < GhostrunnerConfig.SWORD_RANGE_FORWARD_MIN) return false;
        if (fwd > GhostrunnerConfig.SWORD_RANGE_FORWARD_MAX) return false;
        if (Math.abs(side) > GhostrunnerConfig.SWORD_RANGE_SIDE) return false;
        if (vert < GhostrunnerConfig.SWORD_RANGE_VERT_MIN) return false;
        if (vert > GhostrunnerConfig.SWORD_RANGE_VERT_MAX) return false;
        return true;
    }

    /**
     * 眼睛到判定点之间是否有方块遮挡。
     * 用碰撞体（COLLIDER）做 clip，和 vanilla 近战选目标规则一致——隔墙不砍。
     * ClipContext 有 Entity / CollisionContext 两个重载，传裸 null 会歧义，
     * 这里传攻击者作为碰撞上下文（vanilla 拾取射线同款做法）。
     */
    private static boolean isOccluded(ServerLevel level, Entity attacker, Vec3 from, Vec3 to) {
        BlockHitResult result = level.clip(new ClipContext(from, to,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, attacker));
        return result.getType() != HitResult.Type.MISS;
    }

    /**
     * AABB 上离 {@code point} 最近的点。
     */
    private static Vec3 closestPointOnBox(AABB box, Vec3 point) {
        double x = Math.max(box.minX, Math.min(point.x, box.maxX));
        double y = Math.max(box.minY, Math.min(point.y, box.maxY));
        double z = Math.max(box.minZ, Math.min(point.z, box.maxZ));
        return new Vec3(x, y, z);
    }

    // ================================================================
    // 格挡判定
    // ================================================================

    /**
     * 目标是否格挡成功。成功则弹开攻击者，返回 true。
     * <p>两类格挡：
     * <ul>
     * <li>幽灵行者格挡：走 {@link BlockHandler#tryBlock}</li>
     * <li>原版盾牌格挡：无条件成功</li>
     * </ul>
     * <p>两者都要求目标面向攻击者。
     */
    private static boolean tryBlockedByTarget(ServerPlayer attacker, LivingEntity target, Vec3 attackLook) {
        if (!isFacingAttacker(target, attacker)) return false;

        // 幽灵行者格挡
        if (target instanceof Player targetPlayer && GhostrunnerPlayer.isGhostrunner(targetPlayer)) {
            DamageSource source = attacker.damageSources().playerAttack(attacker);
            if (BlockHandler.tryBlock(targetPlayer, source)) {
                applyShieldKnockback(attacker, attackLook);
                return true;
            }
            return false;
        }

        // 原版盾牌格挡
        if (target.isBlocking()) {
            applyShieldKnockback(attacker, attackLook);
            return true;
        }
        return false;
    }

    /**
     * 目标是否面朝攻击者（水平面判定）。
     */
    private static boolean isFacingAttacker(LivingEntity target, ServerPlayer attacker) {
        Vec3 toAttacker = attacker.position().subtract(target.position());
        double horizLenSq = toAttacker.x * toAttacker.x + toAttacker.z * toAttacker.z;
        if (horizLenSq < GhostrunnerConfig.VEC_EPSILON_SQ) return true; // 重叠视为面对

        Vec3 targetLook = target.getViewVector(1.0F);
        // 只看水平分量，避免垂直视角差影响判定
        double dot = targetLook.x * toAttacker.x + targetLook.z * toAttacker.z;
        return dot > 0.0;
    }

    // ================================================================
    // 弹开
    // ================================================================

    /**
     * 攻击者被盾牌弹开。
     * <p>水平方向沿视线反方向，加一点上抬让弹开更明显。
     */
    private static void applyShieldKnockback(ServerPlayer player, Vec3 look) {
        Vec3 horiz = new Vec3(look.x, 0, look.z);
        if (horiz.lengthSqr() < GhostrunnerConfig.VEC_EPSILON_SQ) {
            horiz = new Vec3(0, 0, 1);
        }
        horiz = horiz.normalize();
        MotionSync.setAndSync(player, -horiz.x * GhostrunnerConfig.SHIELD_KNOCKBACK, GhostrunnerConfig.SHIELD_KNOCKBACK_UP, -horiz.z * GhostrunnerConfig.SHIELD_KNOCKBACK);
        player.fallDistance = 0;
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.SHIELD_BLOCK, SoundSource.PLAYERS, 1.0f, 1.0f);
    }
}