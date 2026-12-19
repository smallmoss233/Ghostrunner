package ghostrunner.mixin.client;

import ghostrunner.GhostrunnerClient;
import ghostrunner.handler.BulletTimeManager;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 子弹时间期间，客户端本地模拟也降频到 1/10，和服务端 2 Hz 的世界对齐。
 * <p>只拦非玩家实体——本地玩家的移动、瞄准、输入保持 20 TPS，
 * 这正是这次把包处理和世界 tick 解耦的目的。
 * <p>箭矢、mob 的客户端预测物理被跳过后，视觉回到原版 2 TPS 的慢速。
 */
@Mixin(ClientLevel.class)
public abstract class BulletTimeClientEntityTickMixin {

    @Inject(method = "tickNonPassenger", at = @At("HEAD"), cancellable = true)
    private void ghostrunner$bulletTimeEntityDecimation(Entity entity, CallbackInfo ci) {
        if (!GhostrunnerClient.inBulletTime) return;
        if (entity instanceof LocalPlayer) return;          // 自己保持满速手感
        if (entity.countPlayerPassengers() > 0) return;      // 骑乘中的玩家不跟着卡
        if (GhostrunnerClient.entityTickCounter % BulletTimeManager.WORLD_TICK_DIVISOR != 0) {
            ci.cancel();
        }
    }
}
