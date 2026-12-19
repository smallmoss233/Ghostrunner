package ghostrunner.handler;

import ghostrunner.api.GRTags;
import ghostrunner.config.GhostrunnerConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * 跑墙。
 * <p>三组职责：
 * <ol>
 *   <li><b>墙面探测</b>——{@link #findWall} 全方向，{@link #findWallInDirection} 单方向</li>
 *   <li><b>进入条件</b>——{@link #canEnter} / {@link #isMovingTowardWall} / {@link #isApproachingWallAtAngle}</li>
 *   <li><b>方向与跳出</b>——{@link #computeLockedDirection} / {@link #velocityFromLockedDirection} / {@link #jumpOffWall}</li>
 * </ol>
 * <p><b>探测规则</b>：相对脚底 {@code WALL_PROBE_LOW} 和 {@code WALL_PROBE_HIGH} 两个高度
 * 都碰到实心方块才算"墙"。单采样会让 1 格矮墙、台阶、天花板边沿都触发跑墙。
 * <p><b>性能约定</b>：{@code findWall} 是全方向扫描（进入时用），
 * {@code findWallInDirection} 是单方向探测（跑墙维持时用）。
 */
public final class WallRunHandler {
    private WallRunHandler() {}

    // ================================================================
    // 墙面探测
    // ================================================================

    /**
     * 全方向探测：返回玩家"最该跑"的那面墙；没有返回 null。
     * <p>角落同时贴两面墙时，选速度朝向分量最大的那面，视线做平手裁决——
     * 不再依赖枚举顺序。
     */
    public static Direction findWall(Player player) {
        Level level = player.level();
        AABB box = player.getBoundingBox().deflate(0.001);
        Vec3 vel = player.getDeltaMovement();
        Vec3 look = player.getViewVector(1.0F);

        Direction best = null;
        double bestScore = -Double.MAX_VALUE;
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            if (!probeWall(level, box, dir)) continue;

            double toward = getTowardWallComponent(vel, dir);
            double lookDot = look.x * dir.getStepX() + look.z * dir.getStepZ();
            double score = toward * 2.0 + lookDot;

            if (score > bestScore) {
                bestScore = score;
                best = dir;
            }
        }
        return best;
    }

    /**
     * 单方向探测：玩家是否仍然贴着指定方向的墙。用于跑墙维持。
     */
    public static boolean findWallInDirection(Player player, Direction dir) {
        if (dir == null || dir.getAxis().isVertical()) return false;
        Level level = player.level();
        AABB box = player.getBoundingBox().deflate(0.001);
        return probeWall(level, box, dir);
    }

    /** 双采样探测：脚底上方 LOW 和 HIGH 两个高度都碰到实心方块才算墙。 */
    private static boolean probeWall(Level level, AABB box, Direction dir) {
        return probeSlice(level, box, dir, GhostrunnerConfig.WALL_PROBE_LOW)
                && probeSlice(level, box, dir, GhostrunnerConfig.WALL_PROBE_HIGH);
    }

    /** 在指定高度探一条 0.05 厚的薄片，沿 dir 偏移 {@code WALL_PROBE}。 */
    private static boolean probeSlice(Level level, AABB box, Direction dir, double yOffset) {
        double off = GhostrunnerConfig.WALL_PROBE;
        AABB probe = new AABB(
                box.minX + dir.getStepX() * off,
                box.minY + yOffset,
                box.minZ + dir.getStepZ() * off,
                box.maxX + dir.getStepX() * off,
                box.minY + yOffset + 0.05,
                box.maxZ + dir.getStepZ() * off);

        BlockPos min = BlockPos.containing(probe.minX, probe.minY, probe.minZ);
        BlockPos max = BlockPos.containing(
                probe.maxX - 1.0E-7, probe.maxY - 1.0E-7, probe.maxZ - 1.0E-7);
        for (BlockPos p : BlockPos.betweenClosed(min, max)) {
            BlockState state = level.getBlockState(p);
            if (state.is(GRTags.WALL_RUN_BLACKLIST)) continue;
            if (state.getCollisionShape(level, p).isEmpty()) continue;
            return true;
        }
        return false;
    }

    /** 玩家脚下是否踩着能站立的方块。 */
    public static boolean hasGroundBelow(Player player) {
        Level level = player.level();
        AABB box = player.getBoundingBox();
        AABB probe = new AABB(
                box.minX + 0.001, box.minY - 0.06, box.minZ + 0.001,
                box.maxX - 0.001, box.minY, box.maxZ - 0.001);
        BlockPos min = BlockPos.containing(probe.minX, probe.minY, probe.minZ);
        BlockPos max = BlockPos.containing(probe.maxX, probe.maxY, probe.maxZ);
        for (BlockPos p : BlockPos.betweenClosed(min, max)) {
            BlockState state = level.getBlockState(p);
            if (state.isAir()) continue;
            if (!state.getCollisionShape(level, p).isEmpty()) return true;
        }
        return false;
    }

    // ================================================================
    // 进入条件
    // ================================================================

    public static boolean canEnter(Player player) {
        if (player.onGround()) return false;
        if (hasGroundBelow(player)) return false;
        if (player.isInWater() || player.isInLava()) return false;
        if (player.isFallFlying()) return false;
        if (player.isShiftKeyDown()) return false;
        if (player.onClimbable()) return false;

        Vec3 vel = player.getDeltaMovement();
        double hSpeedSq = vel.x * vel.x + vel.z * vel.z;
        double min = GhostrunnerConfig.WALL_MIN_ENTRY_H_SPEED;
        return hSpeedSq >= min * min;
    }

    /** 速度在"朝墙"方向上的归一化分量（-1 ~ 1）。 */
    public static double getTowardWallComponent(Vec3 velocity, Direction wall) {
        double vx = velocity.x, vz = velocity.z;
        double hSpeedSq = vx * vx + vz * vz;
        if (hSpeedSq < GhostrunnerConfig.VEC_EPSILON_SQ) return 0;
        double dot = vx * wall.getStepX() + vz * wall.getStepZ();
        return dot / Math.sqrt(hSpeedSq);
    }

    public static boolean isMovingTowardWall(Player player, Direction wall) {
        return getTowardWallComponent(player.getDeltaMovement(), wall)
                >= GhostrunnerConfig.WALL_MIN_ENTRY_TOWARD;
    }

    /** 冲刺方向是否"斜撞"墙面：正撞和擦过都不算。 */
    public static boolean isApproachingWallAtAngle(Vec3 dashDirection, Direction wall) {
        double toward = getTowardWallComponent(dashDirection, wall);
        return toward >= GhostrunnerConfig.WALL_DASH_WINDOW_TOWARD_MIN
                && toward <= GhostrunnerConfig.WALL_DASH_WINDOW_TOWARD_MAX;
    }

    // ================================================================
    // 方向锁定
    // ================================================================

    /**
     * 计算跑墙的锁定方向（水平单位向量）。
     * <p>把视线投影到墙面平面上；视线和墙几乎平行时退化为速度投影。
     *
     * @return null 表示无法确定方向
     */
    public static Vec3 computeLockedDirection(Player player, Direction wall) {
        double nx = wall.getStepX();
        double nz = wall.getStepZ();

        Vec3 look = player.getViewVector(1.0F);
        double dotL = look.x * nx + look.z * nz;
        double px = look.x - dotL * nx;
        double pz = look.z - dotL * nz;
        double lenSq = px * px + pz * pz;

        if (lenSq < GhostrunnerConfig.AIM_EPSILON_SQ) {
            Vec3 vel = player.getDeltaMovement();
            double dotV = vel.x * nx + vel.z * nz;
            px = vel.x - dotV * nx;
            pz = vel.z - dotV * nz;
            lenSq = px * px + pz * pz;
        }
        if (lenSq < GhostrunnerConfig.AIM_EPSILON_SQ) return null;

        double len = Math.sqrt(lenSq);
        return new Vec3(px / len, 0, pz / len);
    }

    /** 从锁定方向算速度（基础跑墙速度）。 */
    public static Vec3 velocityFromLockedDirection(Vec3 lockedDirection) {
        return velocityFromLockedDirection(lockedDirection, GhostrunnerConfig.WALL_RUN_SPEED);
    }

    /** 从锁定方向算速度，带自定义速度（用于动量保留）。 */
    public static Vec3 velocityFromLockedDirection(Vec3 lockedDirection, double speed) {
        return new Vec3(lockedDirection.x * speed, 0.0, lockedDirection.z * speed);
    }

    // ================================================================
    // 跳出
    // ================================================================

    public static void jumpOffWall(Player player, Direction wall) {
        Vec3 vel = player.getDeltaMovement();
        double outX = -wall.getStepX() * GhostrunnerConfig.WALL_JUMP_OUT_H;
        double outZ = -wall.getStepZ() * GhostrunnerConfig.WALL_JUMP_OUT_H;

        int dx = -wall.getStepX();
        int dz = -wall.getStepZ();
        BlockPos climbTarget = ClimbHandler.findClimbTargetInDirection(player, dx, dz);
        double extraUp = 0.0;
        if (climbTarget != null) {
            int heightDiff = climbTarget.getY() - player.blockPosition().getY();
            if (heightDiff >= 2) {
                extraUp = 0.10 * (heightDiff - 1);
            }
        }

        MotionSync.setAndSync(player, vel.x + outX, GhostrunnerConfig.WALL_JUMP_OUT_V + extraUp, vel.z + outZ);
        player.fallDistance = 0;
    }
}