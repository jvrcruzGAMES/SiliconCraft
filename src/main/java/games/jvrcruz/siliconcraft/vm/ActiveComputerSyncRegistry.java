package games.jvrcruz.siliconcraft.vm;

import games.jvrcruz.siliconcraft.NetworkConfig;
import games.jvrcruz.siliconcraft.blockentity.ComputerBlockEntity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Coordinates server-side state tracking without attaching a permanent {@code BlockEntityTicker}
 * to every computer block in the world.
 *
 * <p>On each server tick, updates the lock-free cached {@code serverGameTime} for {@code TIME},
 * drains the bounded {@link PeripheralTickQueue}, and syncs terminal/framebuffer/audio packets
 * only for actively running or recently stopped computers.</p>
 */
public final class ActiveComputerSyncRegistry {
    private static final Set<ComputerBlockEntity> ACTIVE = ConcurrentHashMap.newKeySet();
    private static volatile long serverGameTime = 0L;

    private ActiveComputerSyncRegistry() {}

    public static void register(ComputerBlockEntity computer) {
        if (computer != null && !computer.isRemoved()) {
            ACTIVE.add(computer);
        }
    }

    public static void unregister(ComputerBlockEntity computer) {
        if (computer != null) {
            ACTIVE.remove(computer);
        }
    }

    public static void updateServerGameTime(long gameTime) {
        serverGameTime = gameTime;
    }

    public static long getServerGameTime() {
        return serverGameTime;
    }

    public static void refreshNetworkPolicies() {
        var policy = NetworkConfig.policy();
        for (ComputerBlockEntity be : ACTIVE) {
            if (!be.isRemoved()) {
                be.getCpu().getNetworkPort().setPolicy(policy);
            }
        }
    }

    public static void onServerTick(MinecraftServer server) {
        if (server != null) {
            ServerLevel overworld = server.overworld();
            if (overworld != null) {
                serverGameTime = overworld.getGameTime();
            }
        }

        PeripheralTickQueue.drainAndExecute();

        if (ACTIVE.isEmpty()) {
            return;
        }

        for (ComputerBlockEntity be : ACTIVE) {
            if (be.isRemoved() || !(be.getLevel() instanceof ServerLevel sl) || !sl.isLoaded(be.getBlockPos())) {
                ACTIVE.remove(be);
                continue;
            }
            if (!be.tickSyncOnly(sl, be.getBlockPos(), be.getBlockState())) {
                ACTIVE.remove(be);
            }
        }
    }

    public static int activeCount() {
        return ACTIVE.size();
    }

    public static void clear() {
        ACTIVE.clear();
        serverGameTime = 0L;
    }
}
