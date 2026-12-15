package spectrum255.rogueengine.dimension;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.instance.BoxDefinition;
import spectrum255.rogueengine.instance.BoxInstance;
import spectrum255.rogueengine.runtime.Diagnostics;
import spectrum255.rogueengine.runtime.DiagnosticsSettings.Channel;
import spectrum255.rogueengine.runtime.ServerRuntime;

/**
 * Remembers which box a player is travelling on behalf of while they stand in space the whole server shares.
 *
 * <p>A box and the vanilla overworld use the same nether, so nothing about the dimension a player is standing in
 * says who sent them. Without this record a portal in that nether can only answer to the world, and a player who
 * built it inside a box ends up in the real overworld on the way back.
 *
 * <p>The memory map is authoritative for a running server and the file only carries the claim across a restart, so
 * a failed write costs the return trip and nothing else. That is why no write here is allowed to block a move.
 */
public final class PlayerAffiliationService {
	private final ServerRuntime runtime;
	private final PlayerAffiliationStore store;
	private final Map<UUID, PlayerAffiliationRecord> active = new ConcurrentHashMap<>();
	private final Map<UUID, ResourceKey<Level>> pendingSources = new ConcurrentHashMap<>();

	public PlayerAffiliationService(ServerRuntime runtime, PlayerAffiliationStore store) {
		this.runtime = runtime;
		this.store = store;
	}

	/** Remembers where the player stood, because the arrival hook cannot see it any more. */
	public void beforeDimensionChange(ServerPlayer player) {
		pendingSources.put(player.getUUID(), player.level().dimension());
	}

	public void afterDimensionChange(ServerPlayer player, boolean accepted) {
		ResourceKey<Level> source = pendingSources.remove(player.getUUID());
		if (!accepted || source == null) {
			return;
		}
		UUID playerId = player.getUUID();
		ResourceKey<Level> target = player.level().dimension();
		switch (PlayerAffiliationPolicy.evaluate(source, target, fallback(), PlayerAffiliationService::isBox)) {
			case CLEAR -> clear(playerId);
			case SET -> record(playerId, source);
			case KEEP -> {
			}
		}
	}

	/**
	 * A player who comes back online was dropped by vanilla wherever their own save said, without any move we could
	 * judge, so the stored claim has to agree with where they actually stand.
	 */
	public void recoverOnJoin(ServerPlayer player) {
		UUID playerId = player.getUUID();
		if (active.containsKey(playerId)) {
			revalidate(player);
			return;
		}
		Optional<PlayerAffiliationRecord> stored;
		try {
			stored = store.read(playerId);
		} catch (IOException exception) {
			RogueEngine.LOGGER.warn("Could not read the affiliation of {}, continuing without it", playerId, exception);
			stored = Optional.empty();
		}
		stored.ifPresent(record -> {
			if (usable(player.level().dimension(), record)) {
				active.put(playerId, record);
				Diagnostics.trace(Channel.TRANSFER, "restored affiliation player={} box={}", playerId,
						record.boxInstanceId());
			} else {
				discard(playerId);
			}
		});
	}

	/** Drops the in-memory claim only; the file waits for the player's next login. */
	public void release(ServerPlayer player) {
		pendingSources.remove(player.getUUID());
		active.remove(player.getUUID());
	}

	/** Re-checks a claim after an event that moved the player without a teleport we intercept, such as a respawn. */
	public void revalidate(ServerPlayer player) {
		UUID playerId = player.getUUID();
		PlayerAffiliationRecord record = active.get(playerId);
		if (record != null && !usable(player.level().dimension(), record)) {
			clear(playerId);
		}
	}

	/** Forgets a retired box for everybody online, so no portal keeps answering to it. */
	public void forgetBox(UUID instanceId) {
		active.forEach((playerId, record) -> {
			if (record.boxInstanceId().equals(instanceId)) {
				clear(playerId);
			}
		});
	}

	/**
	 * The level a marked player should be sent back to when they use a portal in shared space, or null when the
	 * world answers this portal on its own.
	 */
	public ServerLevel returnLevel(ServerPlayer player) {
		UUID playerId = player.getUUID();
		PlayerAffiliationRecord record = active.get(playerId);
		if (record == null) {
			return null;
		}
		if (!usable(player.level().dimension(), record)) {
			clear(playerId);
			return null;
		}
		ServerLevel level = runtime.dimensions().get(BoxInstance.dimensionKey(record.boxInstanceId()));
		if (level == null) {
			Diagnostics.trace(Channel.TRANSFER, "affiliation of {} points at an unloaded box {}", playerId,
					record.boxInstanceId());
			clear(playerId);
			return null;
		}
		return level;
	}

	private boolean usable(ResourceKey<Level> where, PlayerAffiliationRecord record) {
		if (!PlayerAffiliationPolicy.mayHoldRecord(where, fallback(), PlayerAffiliationService::isBox)) {
			return false;
		}
		return runtime.boxes().get(record.boxInstanceId()).map(instance -> !instance.state().keepsDimensionClosed())
				.orElse(false);
	}

	private void record(UUID playerId, ResourceKey<Level> departed) {
		BoxDefinition departedBox = runtime.inventories().definitionFor(departed);
		if (departedBox == null) {
			return;
		}
		UUID instanceId = departedBox.instanceId();
		PlayerAffiliationRecord record = new PlayerAffiliationRecord(PlayerAffiliationRecord.CURRENT_SCHEMA_VERSION,
				playerId, instanceId);
		active.put(playerId, record);
		Diagnostics.trace(Channel.TRANSFER, "affiliated player={} box={} from={}", playerId, instanceId,
				departed.identifier());
		try {
			store.write(record);
		} catch (IOException exception) {
			RogueEngine.LOGGER.warn("Could not store the affiliation of {} with box {}", playerId, instanceId,
					exception);
		}
	}

	private void clear(UUID playerId) {
		pendingSources.remove(playerId);
		active.remove(playerId);
		discard(playerId);
	}

	private void discard(UUID playerId) {
		active.remove(playerId);
		try {
			store.delete(playerId);
		} catch (IOException exception) {
			RogueEngine.LOGGER.warn("Could not delete the affiliation file of {}", playerId, exception);
		}
	}

	private ResourceKey<Level> fallback() {
		return ResourceKey.create(Registries.DIMENSION, runtime.settings().fallbackDimension());
	}

	/**
	 * Read off the key rather than off {@link DimensionSeeds}: a box's own satellite is space the box owns, so a
	 * player who steps from it into shared space is exactly the case a claim is for, and one who steps from shared
	 * space into it has arrived and owes no claim any more.
	 */
	private static boolean isBox(ResourceKey<Level> dimension) {
		return FamilyKeys.isBox(dimension);
	}
}
