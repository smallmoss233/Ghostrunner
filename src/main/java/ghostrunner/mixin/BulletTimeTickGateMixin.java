package ghostrunner.mixin;

import ghostrunner.handler.BulletTimeManager;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

@Mixin(MinecraftServer.class)
public abstract class BulletTimeTickGateMixin {

    @Shadow
    protected abstract void tickConnection();

    @Inject(method = "tickServer", at = @At("HEAD"), cancellable = true)
    private void ghostrunner$bulletTimeGate(BooleanSupplier haveTime, CallbackInfo ci) {
        if (BulletTimeManager.shouldRunWorldTick()) return;
        // 世界这一 tick 不跑；补一次 tickConnection 让出站包照常 flush——
        // vanilla 空服暂停路径（tickServer 里 emptyTicks 分支）就是这个模式
        this.tickConnection();
        ci.cancel();
    }
}
