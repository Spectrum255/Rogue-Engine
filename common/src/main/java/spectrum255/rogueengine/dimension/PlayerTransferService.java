package spectrum255.rogueengine.dimension;

import java.io.IOException;
import java.io.UncheckedIOException;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.instance.BoxDefinition;
import spectrum255.rogueengine.profile.BoxProfile;
import spectrum255.rogueengine.runtime.Diagnostics;
import spectrum255.rogueengine.runtime.DiagnosticsSettings.Channel;
import spectrum255.rogueengine.runtime.ServerRuntime;
import spectrum255.rogueengine.worldgen.BoundedNoiseGenerator;
import spectrum255.rogueengine.worldgen.CentralIslandGenerator;

public final class PlayerTransferService {
	private final ServerRuntime runtime;

	public PlayerTransferService(ServerRuntime runtime) {
		this.runtime = runtime;
	}

	public void teleport(ServerPlayer player, BoxDefinition definition) {
		ServerLevel level = runtime.dimensions().get(spectrum255.rogueengine.instance.BoxInstance.dimensionKey(definition.instanceId()));
		if (level == null) {
			Diagnostics.trace(Channel.TRANSFER, "teleport refused box={} player={} - the dimension is not active",
					definition.instanceId(), player.getUUID());
			throw new IllegalStateException("Box dimension is not active");
		}
		BoxProfile profile = definition.profile(level.getServer().registryAccess());
		BlockPos target;
		float yaw = player.getYRot();
		if (profile.spawn() instanceof BoxProfile.FixedSpawn fixed) {
			target = BoxEntryTarget.block(fixed);
			yaw = fixed.yaw();
		} else {
			double centerX = profile.border().centerX();
			double centerZ = profile.border().centerZ();
			int targetY = 64;
			if (level.getChunkSource().getGenerator() instanceof BoundedNoiseGenerator bounded) {
				centerX = bounded.boundary().centerX();
				centerZ = bounded.boundary().centerZ();
			}
			if (level.getChunkSource().getGenerator() instanceof CentralIslandGenerator island) {
				centerX = island.boundary().centerX();
				centerZ = island.boundary().centerZ();
				targetY = island.spawnY();
			}
			target = new BlockPos((int) centerX, targetY, (int) centerZ);
		}
		final float teleportYaw = yaw;
		Diagnostics.trace(Channel.TRANSFER, "teleport player={} box={} dimension={} target={} searchSafeSpawn={} radius={}",
				player.getUUID(), definition.instanceId(), level.dimension().identifier(), target,
				SpawnPreparationPolicy.shouldSearch(profile.spawn()), runtime.settings().preloadRadius());
		runtime.preparation().prepare(player, level, target, runtime.settings().preloadRadius(),
				SpawnPreparationPolicy.shouldSearch(profile.spawn()), spawn -> {
			try {
				runtime.inventories().beginTeleport(player, level.dimension());
			} catch (IOException exception) {
				throw new UncheckedIOException(exception);
			}
			ServerPlayer teleported = player.teleport(new TeleportTransition(level,
					new Vec3(spawn.getX() + 0.5, spawn.getY(), spawn.getZ() + 0.5), Vec3.ZERO, teleportYaw, 0.0F,
					TeleportTransition.DO_NOTHING));
			if (teleported == null) {
				RogueEngine.LOGGER.warn("Box teleport for {} was rejected by the server", player.getUUID());
			}
		});
	}

	public void evacuate(ServerPlayer player) {
		TeleportTransition transition = runtime.respawns().forcedReturnTransition(player);
		try {
			runtime.inventories().beginTeleport(player, transition.newLevel().dimension());
		} catch (IOException exception) {
			throw new UncheckedIOException(exception);
		}
		ServerPlayer teleported = player.teleport(transition);
		if (teleported == null) {
			throw new IllegalStateException("Evacuation teleport was rejected");
		}
	}
}
