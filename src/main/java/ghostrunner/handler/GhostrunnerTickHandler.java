package ghostrunner.handler;

import ghostrunner.config.GhostrunnerConfig;
import ghostrunner.data.GhostrunnerData;
import ghostrunner.network.GhostrunnerNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.phys.Vec3;

/**
 * 幽灵行者玩家的主 tick 调度。每个 tickXxx 只负责一个子系统。
 */
public final class GhostrunnerTickHandler {

    private GhostrunnerTickHandler() {}

    private static final int LOCK_FOOD_LEVEL = 20;
    private static final float LOCK_SATURATION = 20.0F;

    // ================================================================
    // 0. 主调度
    // ================================================================
    public static void serverTick(Player self, GhostrunnerData data) {
        tickDashDecay(self, data);

        if (!data.ascended) {
            tickNonGhostrunnerExit(self, data);
            return;
        }

        tickEnvironmentLocks(self);
        tickBulletTimeEnterBuffer(self, data); // ← 新接线：起跳同帧按也生效
        tickBulletTime(self, data);
        if (tickWaterLavaDeath(self)) return;
        tickFallDistanceReset(self);
        tickTimers(data);
        tickAirborneTracker(self, data);
        tickWallRunStateMachine(self, data);
        tickBlocking(self, data);
        tickStaminaRecovery(data);
        tickAirDashReset(self, data);
        syncNetwork(self, data);
    }

    // ================================================================
    // 1. 冲刺保持（原衰减）
    // ================================================================
    private static void tickDashDecay(Player self, GhostrunnerData data) {
        if (data.dashDecayTicks <= 0) return;
        if (self.onGround() || data.wallRunning || self.isInWater() || self.isInLava()) {
            data.dashDecayTicks = 0;
            return;
        }
        Vec3 dir = data.dashDirection;
        if (dir.lengthSqr() < GhostrunnerConfig.VEC_EPSILON_SQ) {
            data.dashDecayTicks = 0;
            return;
        }
        data.dashDecayTicks--;

        // 截止帧：窗口结束的这一 tick，水平速度硬砍回常速——冲刺"到此为止"
        if (data.dashDecayTicks == 0) {
            MotionSync.setAndSync(self,
                    dir.x * GhostrunnerConfig.DASH_EXIT_SPEED,
                    self.getDeltaMovement().y,
                    dir.z * GhostrunnerConfig.DASH_EXIT_SPEED);
            return;
        }

        // 保持期：速度锁死在冲刺速度，轨迹固定，不吃物理衰减
        MotionSync.setAndSync(self,
                dir.x * GhostrunnerConfig.DASH_SPEED,
                self.getDeltaMovement().y,
                dir.z * GhostrunnerConfig.DASH_SPEED);
    }

    // ================================================================
    // 2. 非幽灵行者退出
    // ================================================================
    private static void tickNonGhostrunnerExit(Player self, GhostrunnerData data) {
        if (data.wallRunning) {
            detachFromWall(data);
            syncWallRunState(self, data);
        }
        // 防御：非幽灵行者不该在子弹时间里
        if (data.inBulletTime) {
            data.inBulletTime = false;
            BulletTimeManager.applyGravityScale(self, data, false); // ← 还原重力
            if (self instanceof ServerPlayer sp) BulletTimeManager.exit(sp);
        }
    }

    // ================================================================
    // 3. 环境锁定
    // ================================================================
    private static void tickEnvironmentLocks(Player self) {
        FoodData food = self.getFoodData();
        if (food.getFoodLevel() < LOCK_FOOD_LEVEL) food.setFoodLevel(LOCK_FOOD_LEVEL);
        if (food.getSaturationLevel() < LOCK_SATURATION) food.setSaturation(LOCK_SATURATION);
    }

    // ================================================================
    // 4. 子弹时间
    // ================================================================
    public static float computeCurrentStamina(GhostrunnerData data, long nowMs) {
        if (!data.inBulletTime) return data.stamina;
        double elapsedSec = (nowMs - data.btStartedMs) / 1000.0;
        float consumed = (float) (elapsedSec * GhostrunnerConfig.BT_STAMINA_PER_SECOND);
        return Math.max(0f, data.btStaminaAtStart - consumed);
    }

    private static void tickBulletTime(Player self, GhostrunnerData data) {
        if (!data.inBulletTime) return;
        // 子弹时间滞空：速度按 tick 衰减，避免飘太远；至少缓降，防浮空停滞
        Vec3 vel = self.getDeltaMovement();
        MotionSync.setAndSync(self,
                vel.x * GhostrunnerConfig.BT_TRAVEL_DAMP_H,
                Math.max(vel.y * GhostrunnerConfig.BT_TRAVEL_DAMP_V, GhostrunnerConfig.BT_TRAVEL_MIN_VY),
                vel.z * GhostrunnerConfig.BT_TRAVEL_DAMP_H);
        if (computeCurrentStamina(data, System.currentTimeMillis()) <= 0f) {
            exitBulletTimeAndDash(self, data);
        }
    }

    private static void tickBulletTimeEnterBuffer(Player self, GhostrunnerData data) {
        if (data.inBulletTime) {
            data.btEnterBufferUntilMs = 0L;
            return;
        }
        if (data.btEnterBufferUntilMs == 0L) return;
        if (System.currentTimeMillis() > data.btEnterBufferUntilMs) {
            data.btEnterBufferUntilMs = 0L; // 过期放弃
            return;
        }
        if (tryEnterBulletTime(self, data)) {
            data.btEnterBufferUntilMs = 0L;
        }
    }

    public static boolean tryEnterBulletTime(Player self, GhostrunnerData data) {
        if (!data.ascended) return false; // 非幽灵行者禁止
        if (data.inBulletTime) return false;
        if (self.onGround() || WallRunHandler.hasGroundBelow(self)) return false;
        if (self.isInWater() || self.isInLava()) return false;
        if (self.isFallFlying()) return false;
        if (data.stamina < GhostrunnerConfig.BT_MIN_STAMINA) return false;
        if (data.airDashUsed) return false;

        long nowMs = System.currentTimeMillis();
        data.inBulletTime = true;
        BulletTimeManager.applyGravityScale(self, data, true); // ← 子弹时间低重力
        data.btStartedMs = nowMs;
        data.btStaminaAtStart = data.stamina;
        data.btAim = self.getViewVector(1.0F).normalize();
        data.airDashUsed = true;
        data.dashDecayTicks = 0; // 清掉冲刺保持窗口，别和子弹时间阻尼抢速度

        if (data.wallRunning) {
            detachFromWall(data); // 跑墙中进子弹时间 → 先离墙，别和跑墙状态机抢速度
            syncWallRunState(self, data); // 子弹时间期间状态机不跑，这里不同步客户端会一直显示跑墙
        }

        if (self instanceof ServerPlayer sp) {
            BulletTimeManager.enter(sp);
            sp.level().playSound(null, sp.getX(), sp.getY(), sp.getZ(),
                    SoundEvents.BEACON_ACTIVATE, SoundSource.PLAYERS, 0.6f, 1.8f);
            ServerPlayNetworking.send(sp, new GhostrunnerNetworking.BulletTimeStatePayload(true, 0f));
        }
        return true;
    }

    public static void exitBulletTimeAndDash(Player self, GhostrunnerData data) {
        if (!data.inBulletTime) return;

        long nowMs = System.currentTimeMillis();
        data.stamina = computeCurrentStamina(data, nowMs);
        data.inBulletTime = false;
        BulletTimeManager.applyGravityScale(self, data, false); // ← 还原重力
        data.btStartedMs = 0L;
        data.btStaminaAtStart = 0f;
        data.fallGraceUntilMs = nowMs + GhostrunnerConfig.BT_FALL_GRACE_MILLIS;

        if (self instanceof ServerPlayer sp) BulletTimeManager.exit(sp);

        Vec3 dir = data.btAim;
        if (dir.lengthSqr() < GhostrunnerConfig.AIM_EPSILON_SQ) {
            dir = self.getViewVector(1.0F).normalize();
        }

        // 垂直分量放开：瞄准朝上就真的往上冲
        double vx = dir.x * GhostrunnerConfig.BT_RELEASE_SPEED;
        double vz = dir.z * GhostrunnerConfig.BT_RELEASE_SPEED;
        double vy = Math.max(-GhostrunnerConfig.BT_RELEASE_DOWN_MAX,
                Math.min(GhostrunnerConfig.BT_RELEASE_UP_MAX,
                        dir.y * GhostrunnerConfig.BT_RELEASE_SPEED + 0.05));

        MotionSync.setAndSync(self, vx, vy, vz);
        self.fallDistance = 0;

        // 明显朝上（仰角足够）就不开保持窗口：
        // 让速度顺着瞄准方向走，别被残留的 dashDirection 拽着横飞
        if (dir.y >= GhostrunnerConfig.BT_UP_DASH_MIN_PITCH) {
            data.dashDirection = Vec3.ZERO;
            data.dashDecayTicks = 0;
            data.dashWindowTicks = 0;
        } else {
            Vec3 horizDir = new Vec3(dir.x, 0, dir.z);
            if (horizDir.lengthSqr() > GhostrunnerConfig.VEC_EPSILON_SQ) {
                data.dashDirection = horizDir.normalize();
            }
            data.dashDecayTicks = GhostrunnerConfig.DASH_DECAY_TICKS;
            data.dashWindowTicks = GhostrunnerConfig.DASH_WALL_WINDOW_TICKS;
        }

        if (self instanceof ServerPlayer sp) {
            sp.level().playSound(null, sp.getX(), sp.getY(), sp.getZ(),
                    SoundEvents.PLAYER_ATTACK_SWEEP, SoundSource.PLAYERS, 1.0f, 1.4f);
            ServerPlayNetworking.send(sp, new GhostrunnerNetworking.BulletTimeStatePayload(false, data.stamina));
            ServerPlayNetworking.send(sp, new GhostrunnerNetworking.NoticePayload(
                    GhostrunnerNetworking.NoticePayload.Notice.DASH_SUCCESS));
        }
    }

    public static void updateBulletTimeAim(GhostrunnerData data, Vec3 direction) {
        if (!data.inBulletTime) return;
        if (direction.lengthSqr() < GhostrunnerConfig.AIM_EPSILON_SQ) return;
        data.btAim = direction.normalize();
    }

    // ================================================================
    // 5. 水/岩浆真即死
    // ================================================================
    private static boolean tickWaterLavaDeath(Player self) {
        if (!self.isInWater() && !self.isInLava()) return false;
        if (self.level() instanceof ServerLevel serverLevel) {
            self.hurtServer(serverLevel, self.damageSources().genericKill(), Float.MAX_VALUE);
        }
        return true;
    }

    // ================================================================
    // 6. 摔落清零
    // ================================================================
    private static void tickFallDistanceReset(Player self) {
        if (self.fallDistance > 0) self.fallDistance = 0;
    }

    // ================================================================
    // 7. 计时器
    // ================================================================
    private static void tickTimers(GhostrunnerData data) {
        if (data.wallRunCooldown > 0) data.wallRunCooldown--;
        if (data.dashWindowTicks > 0) data.dashWindowTicks--;
    }

    // ================================================================
    // 8. 空中计时
    // ================================================================
    private static void tickAirborneTracker(Player self, GhostrunnerData data) {
        boolean grounded = self.onGround() || WallRunHandler.hasGroundBelow(self);
        if (grounded) data.airborneTicks = 0;
        else data.airborneTicks++;
    }

    // ================================================================
    // 9. 跑墙状态机
    // ================================================================
    private static void tickWallRunStateMachine(Player self, GhostrunnerData data) {
        if (data.inBulletTime) return; // 子弹时间冻结跑墙
        if (data.wallRunning) {
            updateWallRun(self, data);
        } else {
            tryEnterWallRun(self, data);
        }
        syncWallRunState(self, data);
    }

    private static void tryEnterWallRun(Player self, GhostrunnerData data) {
        // 冲刺窗口：斜撞直接触发，不看冷却/滞空时长，但必须已离地——
        // 否则地面冲刺贴墙斜撞会在站着的状态下误入跑墙
        if (data.dashWindowTicks > 0 && !self.onGround()) {
            Direction wall = WallRunHandler.findWall(self);
            if (wall != null && WallRunHandler.isApproachingWallAtAngle(data.dashDirection, wall)) {
                Vec3 locked = WallRunHandler.computeLockedDirection(self, wall);
                if (locked != null) {
                    enterWallRun(self, data, wall, locked);
                    data.dashWindowTicks = 0;
                    return;
                }
            }
        }

        // 常规流程：冷却 → 滞空时长 → 离地/环境 → 墙面 → 朝墙移动 → 锁定方向
        if (data.wallRunCooldown > 0) return;
        if (data.airborneTicks < GhostrunnerConfig.WALL_MIN_AIRBORNE_TICKS) return;
        if (!WallRunHandler.canEnter(self)) return;
        Direction wall = WallRunHandler.findWall(self);
        if (wall == null) return;
        if (!WallRunHandler.isMovingTowardWall(self, wall)) return;
        Vec3 locked = WallRunHandler.computeLockedDirection(self, wall);
        if (locked == null) return;
        enterWallRun(self, data, wall, locked);
    }

    private static void updateWallRun(Player self, GhostrunnerData data) {
        data.wallRunTicks++;

        if (self.isInWater() || self.isInLava()) {
            exitWallRun(data);
            return;
        }

        // 墙消失给宽限，防单帧判定抖动导致频繁掉墙
        if (!WallRunHandler.findWallInDirection(self, data.wallSide)) {
            if (++data.wallMissingTicks >= GhostrunnerConfig.WALL_MISS_GRACE_TICKS) {
                exitWallRun(data);
                return;
            }
        } else {
            data.wallMissingTicks = 0;
        }

        // 动量缓慢衰减回基础跑墙速度
        data.wallRunSpeed += (GhostrunnerConfig.WALL_RUN_SPEED - data.wallRunSpeed)
                * GhostrunnerConfig.WALL_SPEED_DECAY;

        // 平滑贴向锁定方向，不再每 tick 硬覆盖（原实现会把人"吸"在墙上）
        Vec3 target = WallRunHandler.velocityFromLockedDirection(data.lockedDirection, data.wallRunSpeed);
        Vec3 vel = self.getDeltaMovement();
        double blend = GhostrunnerConfig.WALL_VELOCITY_BLEND;

        MotionSync.setAndSync(self,
                vel.x + (target.x - vel.x) * blend,
                0.0, // ← 跑墙不掉，Y 直接归零
                vel.z + (target.z - vel.z) * blend);
        self.fallDistance = 0;
    }

    private static void enterWallRun(Player self, GhostrunnerData data, Direction wall, Vec3 lockedDirection) {
        data.wallRunning = true;
        data.wallSide = wall;
        data.lockedDirection = lockedDirection;
        data.wallRunTicks = 0;
        data.wallMissingTicks = 0;
        // 冲刺撞墙进跑墙时保留部分动量，上限 WALL_RUN_MAX_SPEED，不再瞬间砸到基础速度
        data.wallRunSpeed = Mth.clamp(
                self.getDeltaMovement().horizontalDistance(),
                GhostrunnerConfig.WALL_RUN_SPEED,
                GhostrunnerConfig.WALL_RUN_MAX_SPEED);
    }

    private static void detachFromWall(GhostrunnerData data) {
        data.wallRunning = false;
        data.wallSide = null;
        data.lockedDirection = Vec3.ZERO;
        data.wallRunTicks = 0;
        data.wallMissingTicks = 0;
        data.wallRunSpeed = 0.0;
    }

    private static void exitWallRun(GhostrunnerData data) {
        detachFromWall(data);
        data.wallRunCooldown = GhostrunnerConfig.WALL_REENTRY_COOLDOWN;
    }

    public static void jumpOffWall(Player self, GhostrunnerData data) {
        if (!data.wallRunning || data.wallSide == null) return;
        if (data.wallRunTicks < GhostrunnerConfig.WALL_MIN_RUN_TICKS) return;
        WallRunHandler.jumpOffWall(self, data.wallSide);
        exitWallRun(data);
    }

    // ================================================================
    // 10. 格挡状态维护
    // ================================================================
    private static void tickBlocking(Player self, GhostrunnerData data) {
        if (!data.blockHeld) return;
        if (!self.getMainHandItem().is(ItemTags.SWORDS)) {
            exitBlock(data);
            return;
        }
        if (data.stamina <= 0f) {
            exitBlock(data);
        }
    }

    private static void exitBlock(GhostrunnerData data) {
        data.blockHeld = false;
        data.blockReleaseMs = System.currentTimeMillis();
    }

    // ================================================================
    // 11. 耐力恢复
    // ================================================================
    private static void tickStaminaRecovery(GhostrunnerData data) {
        if (data.blockHeld) return;
        if (data.inBulletTime) return;
        if (data.stamina >= GhostrunnerConfig.STAMINA_MAX) return;
        data.stamina = Math.min(GhostrunnerConfig.STAMINA_MAX,
                data.stamina + GhostrunnerConfig.STAMINA_RECOVERY_PER_TICK);
    }

    // ================================================================
    // 12. 空中冲刺重置
    // ================================================================
    private static void tickAirDashReset(Player self, GhostrunnerData data) {
        boolean grounded = self.onGround() || WallRunHandler.hasGroundBelow(self);
        if (grounded || data.wallRunning || self.isInWater()) {
            data.airDashUsed = false;
        }
    }

    // ================================================================
    // 13. 网络同步
    // ================================================================
    private static void syncNetwork(Player self, GhostrunnerData data) {
        syncStamina(self, data);
    }

    private static void syncStamina(Player self, GhostrunnerData data) {
        if (!(self instanceof ServerPlayer sp)) return;
        if (data.inBulletTime) return;
        if (Math.abs(data.stamina - data.lastSentStamina) < GhostrunnerConfig.STAMINA_SYNC_THRESHOLD) {
            return;
        }
        data.lastSentStamina = data.stamina;
        ServerPlayNetworking.send(sp, new GhostrunnerNetworking.StaminaPayload(data.stamina));
    }

    private static void syncWallRunState(Player self, GhostrunnerData data) {
        if (!(self instanceof ServerPlayer sp)) return;
        if (data.wallRunning == data.lastSentRunning && data.wallSide == data.lastSentSide) {
            return;
        }
        data.lastSentRunning = data.wallRunning;
        data.lastSentSide = data.wallSide;
        int ordinal = (data.wallRunning && data.wallSide != null) ? data.wallSide.ordinal() : 0;
        ServerPlayNetworking.send(sp, new GhostrunnerNetworking.WallRunStatePayload(data.wallRunning, ordinal));
    }

    // ================================================================
    // 死亡清理
    // ================================================================
    public static void onDeath(Player self, GhostrunnerData data) {
        data.inBulletTime = false;
        BulletTimeManager.applyGravityScale(self, data, false); // ← 还原重力
        data.blockHeld = false;
        data.blockReleaseMs = System.currentTimeMillis();
        if (self instanceof ServerPlayer sp) BulletTimeManager.exit(sp);
    }
}