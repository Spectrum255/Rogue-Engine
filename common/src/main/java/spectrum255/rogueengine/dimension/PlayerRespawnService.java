package spectrum255.rogueengine.dimension;

import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelData.RespawnData;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.dimension.PlayerRespawnPolicy.Settlement;
import spectrum255.rogueengine.instance.BoxDefinition;
import spectrum255.rogueengine.runtime.ServerRuntime;

public final class PlayerRespawnService {
	private final ServerRuntime runtime;
	private final PlayerRespawnStore store;
	/**
	 * Per player, the boxes whose record has not been settled yet - normally just the one they are standing in.
	 * Mirrors the store instead of being the authority, because the old single-value map was memory only: a restart
	 * erased which box a player had stepped out of, and with it the respawn point that box was holding for them.
	 */
	private final Map<UUID, Set<UUID>> openEntries = new HashMap<>();

	public PlayerRespawnService(ServerRuntime runtime, PlayerRespawnStore store) {
		this.runtime = runtime;
		this.store = store;
	}

	/**
	 * Rebuilds the index from the records on disk, once, before anyone can join. Fail soft: an unreadable directory
	 * costs those hand-backs, never the boot, and the files stay where an operator can read them.
	 */
	public void recoverFromStore() {
		assertServerThread();
		openEntries.clear();
		try {
			for (Map.Entry<UUID, Set<UUID>> entry : store.scan().entrySet()) {
				openEntries.put(entry.getKey(), new LinkedHashSet<>(entry.getValue()));
			}
		} catch (IOException exception) {
			RogueEngine.LOGGER.error("Could not rebuild the player respawn index; the records on disk stay unresolved",
					exception);
		}
	}

	public void captureEntry(ServerPlayer player, BoxDefinition destination) throws IOException {
		assertServerThread();
		ResourceKey<Level> source = player.level().dimension();
		Optional<PlayerRespawnRecord> sourceRecord = Optional.empty();
		if (!PlayerRespawnPolicy.isExternalCandidate(source)) {
			BoxDefinition sourceDefinition = runtime.inventories().definitionFor(source);
			if (sourceDefinition != null) {
				sourceRecord = readRecord(player.getUUID(), sourceDefinition.instanceId());
			}
		}
		ServerPlayer.RespawnConfig config = player.getRespawnConfig();
		RespawnData current = config == null ? null : config.respawnData();
		Optional<RespawnData> external = selectEntryRespawn(source, sourceRecord, current)
				.filter(this::isLoadedExternalRespawn);
		store.write(new PlayerRespawnRecord(1, player.getUUID(), destination.instanceId(), external));
		openRecords(player.getUUID()).add(destination.instanceId());
	}

	public void discardEntry(ServerPlayer player, UUID instanceId) {
		assertServerThread();
		forget(player.getUUID(), instanceId);
		deleteRecord(player.getUUID(), instanceId);
	}

	public void afterDimensionTransition(ServerPlayer player) {
		assertServerThread();
		settle(player);
	}

	/**
	 * Settles what a player carries into shared space without a teleport to trigger it, which is how a record
	 * survives a restart: vanilla drops them back in the overworld, still owing that box's respawn point.
	 */
	public void settlePendingReturns(ServerPlayer player) {
		assertServerThread();
		settle(player);
	}

	private void settle(ServerPlayer player) {
		UUID playerId = player.getUUID();
		UUID entered = boxOf(player.level().dimension());
		Set<UUID> open = openEntries.get(playerId);
		if (open == null || open.isEmpty()) {
			return;
		}
		Map<UUID, Settlement> settlements = PlayerRespawnPolicy.settlements(open, entered);
		if (settlements.isEmpty()) {
			if (open.stream().anyMatch(instanceId -> !instanceId.equals(entered))) {
				// Two beds and nothing to say which one the player is leaving behind: handing back the wrong one
				// overwrites the right one, so this reports and waits for the operator.
				RogueEngine.LOGGER.warn("Player {} has {} respawn records open at once: {}; settling none", playerId,
						open.size(), open);
			}
			return;
		}
		for (Map.Entry<UUID, Settlement> settlement : settlements.entrySet()) {
			if (settlement.getValue() == Settlement.HAND_BACK) {
				handBack(player, settlement.getKey());
			} else {
				forget(playerId, settlement.getKey());
				deleteRecord(playerId, settlement.getKey());
			}
		}
	}

	private void handBack(ServerPlayer player, UUID instanceId) {
		UUID playerId = player.getUUID();
		try {
			Optional<RespawnData> external = readRecord(playerId, instanceId)
					.flatMap(PlayerRespawnRecord::respawnData)
					.filter(this::isLoadedExternalRespawn);
			if (external.isPresent()) {
				player.setRespawnPosition(new ServerPlayer.RespawnConfig(external.get(), false), false);
			} else {
				ServerPlayer.RespawnConfig config = player.getRespawnConfig();
				if (config != null && !PlayerRespawnPolicy.isExternalCandidate(config.respawnData().dimension())) {
					player.setRespawnPosition(null, false);
				}
			}
		} finally {
			// A record that cannot be read is retired too: keeping it would leave a box session open that nothing can
			// close, and the next pass would refuse to settle any other record of this player for the same reason.
			forget(playerId, instanceId);
			deleteRecord(playerId, instanceId);
		}
	}

	public void recoverOnJoin(ServerPlayer player) {
		assertServerThread();
		ResourceKey<Level> current = player.level().dimension();
		if (PlayerRespawnPolicy.isExternalCandidate(current)) {
			return;
		}
		BoxDefinition definition = runtime.inventories().definitionFor(current);
		if (definition == null) {
			return;
		}
		openRecords(player.getUUID()).add(definition.instanceId());
		if (readRecord(player.getUUID(), definition.instanceId()).isEmpty()) {
			try {
				store.write(new PlayerRespawnRecord(1, player.getUUID(), definition.instanceId(), Optional.empty()));
			} catch (IOException exception) {
				RogueEngine.LOGGER.warn("Could not initialize player respawn record for {}", player.getUUID(), exception);
			}
		}
	}

	public boolean shouldBlockRespawnUpdate(ServerPlayer player) {
		ResourceKey<Level> current = player.level().dimension();
		return !PlayerRespawnPolicy.isExternalCandidate(current) && !independentRespawn(current);
	}

	public boolean shouldUseFallback(ServerPlayer player) {
		ResourceKey<Level> current = player.level().dimension();
		if (PlayerRespawnPolicy.isExternalCandidate(current)) {
			return false;
		}
		ServerPlayer.RespawnConfig config = player.getRespawnConfig();
		ResourceKey<Level> respawnDimension = config == null ? null : config.respawnData().dimension();
		return PlayerRespawnPolicy.shouldUseFallback(current, independentRespawn(current), respawnDimension,
				respawn -> respawnStaysInside(current, respawn));
	}

	/**
	 * Whether a respawn point sits in the same box as the dimension the player died in, and is reachable. An
	 * unloaded satellite would send vanilla's own lookup to the world's respawn dimension instead, which is the
	 * escape this branch exists to prevent, so a point that cannot be walked to does not count as inside.
	 */
	private boolean respawnStaysInside(ResourceKey<Level> diedIn, ResourceKey<Level> respawn) {
		Optional<UUID> box = FamilyKeys.instanceOf(diedIn);
		return box.isPresent() && box.equals(FamilyKeys.instanceOf(respawn))
				&& runtime.server().getLevel(respawn) != null;
	}

	public TeleportTransition forcedReturnTransition(ServerPlayer player) {
		assertServerThread();
		UUID instanceId = currentInstanceId(player);
		Optional<RespawnData> recorded = instanceId == null ? Optional.empty()
				: readRecord(player.getUUID(), instanceId).flatMap(PlayerRespawnRecord::respawnData);
		// One decision feeds both halves of the transition. The method used to re-test the predicate for the spawn
		// point, and an edit to only one of the two copies sends the player to one dimension with coordinates read
		// out of another.
		Optional<RespawnData> usable = usableReturn(recorded, this::isLoadedExternalRespawn);
		ServerLevel level = usable.map(data -> runtime.server().getLevel(data.dimension()))
				.orElseGet(() -> {
					ResourceKey<Level> fallbackKey = ResourceKey.create(Registries.DIMENSION,
							runtime.settings().fallbackDimension());
					ServerLevel fallback = runtime.server().getLevel(fallbackKey);
					if (fallback == null) {
						throw new IllegalStateException("Fallback dimension is not loaded: " + fallbackKey);
					}
					return fallback;
				});
		RespawnData spawn = usable.orElseGet(level::getRespawnData);
		return new TeleportTransition(level, Vec3.atBottomCenterOf(spawn.pos()), Vec3.ZERO,
				spawn.yaw(), spawn.pitch(), TeleportTransition.DO_NOTHING);
	}

	/**
	 * The recorded respawn point the player may actually be moved to, or empty when the return has to use the
	 * destination level's own respawn data.
	 */
	static Optional<RespawnData> usableReturn(Optional<RespawnData> recorded,
			Predicate<RespawnData> externalAndLoaded) {
		return recorded.filter(externalAndLoaded);
	}

	static Optional<RespawnData> selectEntryRespawn(ResourceKey<Level> sourceDimension,
			Optional<PlayerRespawnRecord> sourceRecord, RespawnData currentRespawn) {
		if (!PlayerRespawnPolicy.isExternalCandidate(sourceDimension)) {
			return sourceRecord.flatMap(PlayerRespawnRecord::respawnData);
		}
		return currentRespawn != null && PlayerRespawnPolicy.isExternalCandidate(currentRespawn.dimension())
				? Optional.of(currentRespawn)
				: Optional.empty();
	}

	/**
	 * Which open record answers for a player standing in {@code standingIn}. Their own box comes first; a player the
	 * server pulled out has no dimension to ask, so the single record still open is theirs. Several of them is the
	 * same unresolvable state {@link #settle} reports instead of guessing.
	 */
	static UUID returnRecord(Collection<UUID> open, UUID standingIn) {
		if (standingIn != null) {
			return standingIn;
		}
		return open.size() == 1 ? open.iterator().next() : null;
	}

	private boolean independentRespawn(ResourceKey<Level> dimension) {
		BoxDefinition definition = runtime.inventories().definitionFor(dimension);
		if (definition == null) {
			return false;
		}
		try {
			return definition.profile(runtime.server().registryAccess()).respawn().independent();
		} catch (RuntimeException exception) {
			RogueEngine.LOGGER.warn("Could not resolve respawn policy for box {}", definition.instanceId(), exception);
			return false;
		}
	}

	private UUID currentInstanceId(ServerPlayer player) {
		return returnRecord(openEntries.getOrDefault(player.getUUID(), Set.of()),
				boxOf(player.level().dimension()));
	}

	private UUID boxOf(ResourceKey<Level> dimension) {
		BoxDefinition definition = runtime.inventories().definitionFor(dimension);
		return definition == null ? null : definition.instanceId();
	}

	private Set<UUID> openRecords(UUID playerId) {
		return openEntries.computeIfAbsent(playerId, key -> new LinkedHashSet<>());
	}

	private void forget(UUID playerId, UUID instanceId) {
		Set<UUID> open = openEntries.get(playerId);
		if (open == null) {
			return;
		}
		open.remove(instanceId);
		if (open.isEmpty()) {
			openEntries.remove(playerId);
		}
	}

	private boolean isLoadedExternalRespawn(RespawnData data) {
		return PlayerRespawnPolicy.isExternalCandidate(data.dimension())
				&& runtime.server().getLevel(data.dimension()) != null;
	}

	private Optional<PlayerRespawnRecord> readRecord(UUID playerId, UUID instanceId) {
		try {
			return store.read(playerId, instanceId);
		} catch (IOException exception) {
			RogueEngine.LOGGER.warn("Could not read player respawn record for {} in {}", playerId, instanceId, exception);
			return Optional.empty();
		}
	}

	private void deleteRecord(UUID playerId, UUID instanceId) {
		try {
			store.delete(playerId, instanceId);
		} catch (IOException exception) {
			RogueEngine.LOGGER.warn("Could not delete player respawn record for {} in {}", playerId, instanceId, exception);
		}
	}

	private void assertServerThread() {
		if (!runtime.server().isSameThread()) {
			throw new IllegalStateException("Respawn transitions must run on the server thread");
		}
	}
}
