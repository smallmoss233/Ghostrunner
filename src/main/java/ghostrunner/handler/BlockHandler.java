package ghostrunner.handler;

import ghostrunner.api.GhostrunnerPlayer;
import ghostrunner.config.GhostrunnerConfig;
import ghostrunner.data.GhostrunnerData;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.phys.Vec3;

/**
 * 格挡与完美格挡。
 * <p><b>时序（新）</b>：按住即生效，无前摇；起手 {@code BLOCK_PARRY_MS} 内是完美窗口；
 * 松开后 {@code BLOCK_RECOVERY_MS}（0.3s）内不能再格挡——防刷窗口。
 */
public final class BlockHandler {
    private BlockHandler() {}

    /** 反伤重入守卫。反伤伤害不再触发格挡判定，防双方完美格挡互相反伤打穿调用栈。仅服务端线程访问。 */
    private static boolean reflecting = false;

    public enum Phase { IDLE, PARRY, BLOCKING, RECOVERY }

    public static Phase currentPhase(GhostrunnerData data, long nowMs) {
        if (data.blockHeld) {
            return (nowMs - data.blockStartMs) < GhostrunnerConfig.BLOCK_PARRY_MS
                    ? Phase.PARRY : Phase.BLOCKING;
        }
        if (nowMs - data.blockReleaseMs < GhostrunnerConfig.BLOCK_RECOVERY_MS) {
            return Phase.RECOVERY;
        }
        return Phase.IDLE;
    }

    public static boolean tryBlock(Player player, DamageSource source) {
        if (reflecting) return false; // 反伤不进格挡判定

        GhostrunnerPlayer gr = GhostrunnerPlayer.of(player);
        GhostrunnerData data = gr.ghostrunner$data();

        if (!player.getMainHandItem().is(ItemTags.SWORDS)) {
            forceCancel(player);
            return false;
        }

        long now = System.currentTimeMillis();
        return switch (currentPhase(data, now)) {
            case IDLE, RECOVERY -> false;
            case PARRY -> handleParry(player, data, source);
            case BLOCKING -> handleNormalBlock(player, data);
        };
    }

    private static boolean handleParry(Player player, GhostrunnerData data, DamageSource source) {
        // ---- 远程：反弹回去 ----
        Entity direct = source.getDirectEntity();
        if (direct instanceof AbstractArrow arrow) {
            if (data.stamina < GhostrunnerConfig.STAMINA_PERFECT_PROJECTILE) {
                forceCancel(player);
                return false;
            }
            data.stamina = Math.max(0f, data.stamina - GhostrunnerConfig.STAMINA_PERFECT_PROJECTILE);
            if (player instanceof ServerPlayer sp) {
                ParryHandler.deflect(sp, arrow, reflectDirection(player, arrow));
            }
            playSound(player, SoundEvents.EXPERIENCE_ORB_PICKUP, 1.0f, 1.5f);
            return true;
        }

        // ---- 近战：反伤 ----
        Entity attacker = source.getEntity();
        if (attacker instanceof LivingEntity living
                && attacker != player
                && player.level() instanceof ServerLevel serverLevel) {
            reflecting = true;
            try {
                living.hurtServer(serverLevel,
                        player.damageSources().playerAttack(player),
                        GhostrunnerConfig.PARRY_REFLECT_DAMAGE);
            } finally {
                reflecting = false;
            }
        }
        playSound(player, SoundEvents.EXPERIENCE_ORB_PICKUP, 1.0f, 1.5f);
        return true;
    }

    /** 朝射手弹回去；没有主人（如发射器射的）就顺着玩家视线。 */
    private static Vec3 reflectDirection(Player player, AbstractArrow arrow) {
        if (arrow.getOwner() instanceof LivingEntity owner && owner != player) {
            return owner.getEyePosition().subtract(arrow.position()).normalize();
        }
        return player.getViewVector(1.0F).normalize();
    }

    private static boolean handleNormalBlock(Player player, GhostrunnerData data) {
        if (data.stamina < GhostrunnerConfig.STAMINA_PER_BLOCK) {
            forceCancel(player);
            return false;
        }
        data.stamina = Math.max(0f, data.stamina - GhostrunnerConfig.STAMINA_PER_BLOCK);
        playSound(player, SoundEvents.SHIELD_BLOCK.value(), 0.8f, 1.2f);
        return true;
    }

    public static void forceCancel(Player player) {
        GhostrunnerData data = GhostrunnerPlayer.of(player).ghostrunner$data();
        if (!data.blockHeld) return;
        data.blockHeld = false;
        data.blockReleaseMs = System.currentTimeMillis();
    }

    private static void playSound(Player player, SoundEvent sound, float volume, float pitch) {
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(),
                sound, SoundSource.PLAYERS, volume, pitch);
    }
}