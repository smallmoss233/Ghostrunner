package ghostrunner.handler;

import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

public final class MotionSync {
    private MotionSync() {}

    public static void syncMotion(Player player) {
        if (player instanceof ServerPlayer sp) {
            sp.connection.send(new ClientboundSetEntityMotionPacket(sp));
        }
    }

    public static void syncMotionToTracking(Entity entity) {
        if (entity.level() instanceof ServerLevel sl) {
            sl.getChunkSource().sendToTrackingPlayers(entity, new ClientboundSetEntityMotionPacket(entity));
        }
    }

    public static void setAndSync(Player player, double vx, double vy, double vz) {
        player.setDeltaMovement(vx, vy, vz);
        syncMotion(player);
    }
}