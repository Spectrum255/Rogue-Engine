package spectrum255.rogueengine.map;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.dimension.BoxEntryTarget;
import spectrum255.rogueengine.dimension.FamilyKeys;
import spectrum255.rogueengine.instance.BoxDefinition;
import spectrum255.rogueengine.instance.BoxInstance;
import spectrum255.rogueengine.instance.BoxManager;
import spectrum255.rogueengine.instance.BoxState;
import spectrum255.rogueengine.map.prebuilt.PrebuiltManifest;
import spectrum255.rogueengine.map.prebuilt.PrebuiltPlacement;
import spectrum255.rogueengine.persistence.AtomicFiles;
import spectrum255.rogueengine.persistence.InstanceJournal;
import spectrum255.rogueengine.runtime.Diagnostics;
import spectrum255.rogueengine.runtime.DiagnosticsSettings.Channel;
import spectrum255.rogueengine.runtime.ServerRuntime;

public final class SceneResetService {
	private static final MapPool.PlacementBudget RESET_BUDGET = new MapPool.PlacementBudget(4, 5, 128, 256);

	private final ServerRuntime runtime;
	/**
	 * Boxes left by their last player, waiting for the end of the tick. Server-thread only: the leave hook and
	 * {@link #tick()} both run there.
	 */
	private final Set<UUID> emptied = new LinkedHashSet<>();

	public SceneResetService(ServerRuntime runtime) {
		this.runtime = runtime;
	}

	public ResetResult reset(UUID id, MapScene.RefreshTrigger trigger) {
		return request(id, trigger);
	}

	public ResetResult request(UUID id, MapScene.RefreshTrigger trigger) {
		if (runtime.isReloading() || runtime.isStopping()) {
			return new Rejected("The engine is reloading or stopping");
		}
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null || instance.state() != BoxState.ACTIVE) {
			return new Rejected("Box is not active: " + id);
		}
		BoxDefinition definition = runtime.journal().definition(id).orElse(null);
		if (definition == null || definition.sceneSnapshot() == null) {
			return new Rejected("Box is not a map scene: " + id);
		}
		ServerLevel level = runtime.dimensions().get(instance.dimensionKey());
		if (level == null) {
			return new Rejected("Box dimension is not loaded: " + id);
		}
		Decision decision = decide(definition.sceneSnapshot().refresh(), trigger, hasPlayersInside(id));
		if (decision == Decision.REJECT) {
			return new Rejected("Reset trigger is not allowed or players are still inside");
		}
		if (decision == Decision.PENDING) {
			try {
				writePending(definition.sceneSnapshot(), trigger);
				return new Pending(id);
			} catch (IOException exception) {
				// Logged here because the death and recovery legs throw the result away, and they are the two that
				// queue this marker. A "not allowed" rejection is an ordinary no, this one is the disk losing a trigger.
				RogueEngine.LOGGER.error("Could not record the pending reset of box {} for trigger {}, the refresh"
						+ " is not queued", id, trigger, exception);
				return new Rejected("Could not record pending reset: " + exception.getMessage());
			}
		}
		return beginReset(instance, level, definition);
	}

	/**
	 * A player leaving a box for good, from the body or from any satellite of its family. The box is the thing that
	 * gets reset and the body is where the scene goes back, but "empty" has always meant the whole box, and once a
	 * family exists a player can be standing in it without being in the body.
	 *
	 * <p>Only queues the check; {@link #tick()} runs it. See the reason there.</p>
	 */
	public void onPlayerLeave(ServerPlayer player) {
		Optional<BoxInstance> candidate = instanceFor(player.level().dimension())
				.filter(instance -> instance.state() == BoxState.ACTIVE);
		if (candidate.isEmpty()) {
			return;
		}
		BoxInstance instance = candidate.get();
		if (runtime.dimensions().get(instance.dimensionKey()) == null || !becomesEmpty(instance.id(), player)) {
			return;
		}
		emptied.add(instance.id());
	}

	/**
	 * The departure checks that were queued, run once the disconnect is over.
	 *
	 * <p>Both loaders fire their leave hook as the first statement of {@code PlayerList#remove}: Fabric injects
	 * {@code ServerPlayerEvents.LEAVE} at {@code @At("HEAD")} and its javadoc says the player has not been removed
	 * from the world yet, and NeoForge's patched {@code remove} opens with {@code firePlayerLoggedOut}. So a
	 * departure cannot ask "is anybody still inside" and get an answer about the world it is leaving - the player
	 * who is going is still in their own level, and was in every run of this hook measured on a real server, which
	 * is why the reset never began and never said anything.</p>
	 *
	 * <p>Waiting for the end of the tick rather than ignoring the leaving player on the spot is what keeps the
	 * promise the whole class is built on: a reset clears the scene under whoever stands in it, the prebuilt shape
	 * throws the dimension directory away, and {@code DimensionService#unload} closes the level without asking
	 * vanilla whether an entity still points at it. All three are only safe once the player is genuinely out of the
	 * list, and one tick later they are. A player who came back into the same box inside that tick is counted again
	 * by {@link #hasPlayersInside}, so the deferral does not reset an occupied box either.</p>
	 */
	public void tick() {
		if (emptied.isEmpty() || runtime.isReloading() || runtime.isStopping()) {
			return;
		}
		List<UUID> due = List.copyOf(emptied);
		emptied.clear();
		for (UUID id : due) {
			try {
				checkEmptied(id);
			} catch (RuntimeException exception) {
				RogueEngine.LOGGER.error("Could not finish the on-empty reset check for box {}", id, exception);
			}
		}
	}

	private void checkEmptied(UUID id) {
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null || instance.state() != BoxState.ACTIVE) {
			return;
		}
		ServerLevel body = runtime.dimensions().get(instance.dimensionKey());
		if (body == null || hasPlayersInside(id)) {
			return;
		}
		BoxDefinition definition = runtime.journal().definition(id).orElse(null);
		if (definition == null || definition.sceneSnapshot() == null) {
			return;
		}
		boolean pending = hasPending(definition.sceneSnapshot());
		if (pending || definition.sceneSnapshot().refresh().triggers().contains(MapScene.RefreshTrigger.ON_EMPTY)) {
			ResetResult result = beginReset(instance, body, definition);
			if (result instanceof Rejected rejected) {
				// Nothing else asks about this one: a departure has no command sender to answer, and the box now sits
				// in RECOVERY_REQUIRED with the reason only inside the returned record.
				RogueEngine.LOGGER.error("Could not reset box {} after its last player left: {}", id,
						rejected.reason());
			}
		}
	}

	/**
	 * Whether this departure is the last one, which means nobody but the leaving player anywhere in the family.
	 * Compared by identity rather than UUID: while a reconnect is being resolved the same account has two
	 * {@code ServerPlayer} objects, and the one that is not going away has to keep the box occupied.
	 */
	private boolean becomesEmpty(UUID id, ServerPlayer departing) {
		return runtime.dimensions().loadedFamily(id).stream()
				.noneMatch(level -> level.players().stream().anyMatch(other -> other != departing));
	}

	public void onDeath(ServerPlayer player) {
		instanceFor(player.level().dimension()).ifPresent(instance -> request(instance.id(), MapScene.RefreshTrigger.ON_DEATH));
	}

	public void completed(UUID id) {
		request(id, MapScene.RefreshTrigger.ON_COMPLETED);
	}

	public void recover(UUID id) {
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null || instance.state() != BoxState.RESETTING) {
			return;
		}
		BoxDefinition definition = runtime.journal().definition(id).orElse(null);
		ServerLevel level = runtime.dimensions().get(instance.dimensionKey());
		if (definition != null && level != null) {
			beginReset(instance, level, definition);
		}
	}

	public static Decision decide(MapScene.RefreshPolicy policy, MapScene.RefreshTrigger trigger, boolean playersOnline) {
		Objects.requireNonNull(policy, "policy");
		Objects.requireNonNull(trigger, "trigger");
		if (!policy.triggers().contains(trigger)) {
			return Decision.REJECT;
		}
		if (!playersOnline) {
			return Decision.RESET;
		}
		return trigger == MapScene.RefreshTrigger.ON_DEATH || trigger == MapScene.RefreshTrigger.ON_COMPLETED
				? Decision.PENDING : Decision.REJECT;
	}

	/**
	 * A prebuilt box is reset by throwing the whole dimension directory away and copying the shared compile
	 * again, so neither the in place clearing nor its volume budget applies to it.
	 */
	public static boolean usesDimensionReplacement(SceneSelectionSnapshot snapshot) {
		return snapshot != null && snapshot.isPrebuilt();
	}

	/**
	 * The reset ceiling as one rule with one message, asked in two places: before a box is created, and before a
	 * reset is begun. Kept as one because the alternative is a box that builds, plays for a session, and then has
	 * every refresh refused for a number nobody told the operator about.
	 *
	 * <p>{@code replacesDimension} is the prebuilt shape, which swaps its whole dimension instead of clearing an
	 * area, so the ceiling says nothing about it and judging it anyway would refuse content that refreshes fine.
	 * The limit is a per-tick budget rather than a property of the scene, which is why it is a setting and why an
	 * author cannot see it coming from the map pack alone.</p>
	 */
	public static Optional<String> resetVolumeRefusal(boolean replacesDimension, MapScene.SceneBounds bounds,
			int maxVolume) {
		if (replacesDimension) {
			return Optional.empty();
		}
		long volume = resetVolume(bounds);
		if (volume <= maxVolume) {
			return Optional.empty();
		}
		return Optional.of("Scene reset area is " + volume + " blocks, above the " + maxVolume
				+ " limit set by max_scene_reset_volume in data/" + RogueEngine.MOD_ID + "/engine.json");
	}

	/** The cuboid a reset clears and re-places, in blocks. */
	public static long resetVolume(MapScene.SceneBounds bounds) {
		return (long) (bounds.max().getX() - bounds.min().getX() + 1)
				* (bounds.max().getY() - bounds.min().getY() + 1)
				* (bounds.max().getZ() - bounds.min().getZ() + 1);
	}

	private ResetResult beginReset(BoxInstance instance, ServerLevel level, BoxDefinition definition) {
		SceneSelectionSnapshot snapshot = definition.sceneSnapshot();
		if (snapshot == null) {
			return new Rejected("Box has no scene snapshot: " + instance.id());
		}
		if (usesDimensionReplacement(snapshot)) {
			return beginPrebuiltReset(instance, definition, snapshot);
		}
		Optional<String> tooLarge = resetVolumeRefusal(usesDimensionReplacement(snapshot), snapshot.bounds(),
				runtime.settings().maxSceneResetVolume());
		if (tooLarge.isPresent()) {
			return new Rejected(tooLarge.get());
		}
		BoxInstance resetting;
		try {
			if (instance.state() == BoxState.ACTIVE) {
				long nextVersion = instance.stateVersion() + 1;
				runtime.journal().appendIntent(new InstanceJournal.WalRecord(UUID.randomUUID(), instance.id(),
						BoxState.ACTIVE, BoxState.RESETTING, instance.stateVersion(), nextVersion,
						"COMPLETE_RESET", System.currentTimeMillis()));
				runtime.journal().commit(instance.withState(BoxState.RESETTING, nextVersion));
				var transitioned = runtime.boxes().transition(instance.id(), BoxState.RESETTING, instance.stateVersion());
				if (transitioned instanceof BoxManager.Rejected rejected) {
					throw new IllegalStateException(rejected.reason());
				}
				resetting = runtime.boxes().get(instance.id()).orElseThrow();
			} else {
				resetting = instance;
			}
			clearPending(snapshot);
			clearScene(level, snapshot);
		} catch (Exception exception) {
			markRecoveryRequired(instance, exception.getMessage());
			return new Rejected("Reset failed: " + exception.getMessage());
		}

		MapScene.Source source = new MapScene.Source(snapshot.sourceKind(), snapshot.sourceId());
		long startedAt = System.nanoTime();
		Diagnostics.trace(Channel.RESET, "reset started box={} dimension={} source={}={} inPlaceClear=true",
				instance.id(), level.dimension().identifier(), snapshot.sourceKind(), snapshot.sourceId());
		MapScene scene = new MapScene(snapshot.sourceKind() == MapScene.SourceKind.SNAPSHOT ? 2 : 1, source,
				snapshot.bounds(), snapshot.anchor(), snapshot.spawn(), snapshot.rotation(), snapshot.mirror(),
				snapshot.processorIds(), snapshot.refresh());
		CompletableFuture<StructureScenePlacer.PlacementResult> future;
		try {
			Path sourcePath = runtime.sceneCache().resolve(snapshot.cachePath());
			future = snapshot.sourceKind() == MapScene.SourceKind.SNAPSHOT
					? runtime.snapshotPlacement().place(level, sourcePath, snapshot.sceneHash(), scene,
							snapshot.anchor(), RESET_BUDGET)
					: runtime.scenePlacement().place(level, sourcePath, scene, snapshot.anchor(), RESET_BUDGET);
		} catch (IOException exception) {
			markRecoveryRequired(resetting, exception.getMessage());
			return new Rejected("Reset failed: " + exception.getMessage());
		}
		future.whenComplete((result, error) -> runtime.server().execute(() -> {
			if (error != null) {
				Diagnostics.trace(Channel.RESET, "reset placement failed box={} after {}ms", instance.id(),
						Diagnostics.millisSince(startedAt));
				markRecoveryRequired(resetting, error.getMessage());
				return;
			}
			try {
				String unsafe = SpawnSafety.unsafeReason(level, result.spawn());
				if (unsafe != null) {
					throw new IllegalStateException("Reset scene spawn is not safe: " + unsafe);
				}
				String entry = BoxEntryTarget.unsafeEntryReason(level, definition);
				if (entry != null) {
					throw new IllegalStateException("Box entry point is not safe: " + entry);
				}
				completeReset(instance, resetting, definition, snapshot);
				Diagnostics.trace(Channel.RESET, "reset done box={} spawn={} waited={}ms", instance.id(), result.spawn(),
						Diagnostics.millisSince(startedAt));
			} catch (Exception exception) {
				Diagnostics.trace(Channel.RESET, "reset finalisation failed box={} after {}ms: {}", instance.id(),
						Diagnostics.millisSince(startedAt), String.valueOf(exception));
				markRecoveryRequired(resetting, exception.getMessage());
			}
		}));
		return new Started(instance.id());
	}

	private void completeReset(BoxInstance instance, BoxInstance resetting, BoxDefinition definition,
			SceneSelectionSnapshot snapshot) throws IOException {
		SceneSelectionSnapshot updatedSnapshot = snapshot.withResetCount(snapshot.resetCount() + 1);
		BoxDefinition updatedDefinition = new BoxDefinition(definition.instanceId(), definition.profileId(),
				definition.profileJson(), definition.profileHash(), definition.dependencyHash(),
				definition.levelStemJson(), definition.seed(), updatedSnapshot);
		runtime.journal().updateDefinition(updatedDefinition);
		long nextVersion = resetting.stateVersion() + 1;
		runtime.journal().commit(resetting.withState(BoxState.ACTIVE, nextVersion));
		var transitioned = runtime.boxes().transition(instance.id(), BoxState.ACTIVE, resetting.stateVersion());
		if (transitioned instanceof BoxManager.Rejected rejected) {
			throw new IllegalStateException(rejected.reason());
		}
	}

	/**
	 * Prebuilt reset: unload, delete the dimension directory, copy the shared compile back, reload.
	 * Terrain fidelity is guaranteed by the byte copy, which is why this path never touches
	 * {@code setBlockState}.
	 */
	private ResetResult beginPrebuiltReset(BoxInstance instance, BoxDefinition definition,
			SceneSelectionSnapshot snapshot) {
		PrebuiltManifest manifest;
		Path sourceDirectory;
		try {
			String cacheKey = snapshot.prebuiltCacheKey()
					.orElseThrow(() -> new IllegalStateException("Prebuilt box has no cache key"));
			manifest = runtime.prebuilt().compiler().manifest(cacheKey)
					.orElseThrow(() -> new IllegalStateException("Prebuilt compile is missing: " + cacheKey));
			Optional<String> reason = runtime.prebuiltPlacement().rejectionReason(manifest);
			if (reason.isPresent()) {
				return new Rejected(reason.get());
			}
			sourceDirectory = runtime.prebuilt().sourceDirectory(snapshot.sourceId());
		} catch (Exception exception) {
			return new Rejected("Reset refused: " + exception.getMessage());
		}
		BoxInstance resetting;
		Path dimensionDirectory;
		try {
			if (instance.state() == BoxState.ACTIVE) {
				long nextVersion = instance.stateVersion() + 1;
				runtime.journal().appendIntent(new InstanceJournal.WalRecord(UUID.randomUUID(), instance.id(),
						BoxState.ACTIVE, BoxState.RESETTING, instance.stateVersion(), nextVersion,
						"COMPLETE_RESET", System.currentTimeMillis()));
				runtime.journal().commit(instance.withState(BoxState.RESETTING, nextVersion));
				var transitioned = runtime.boxes().transition(instance.id(), BoxState.RESETTING, instance.stateVersion());
				if (transitioned instanceof BoxManager.Rejected rejected) {
					throw new IllegalStateException(rejected.reason());
				}
				resetting = runtime.boxes().get(instance.id()).orElseThrow();
			} else {
				resetting = instance;
			}
			clearPending(snapshot);
			dimensionDirectory = runtime.dimensions().directory(instance.dimensionKey());
			// The family, not the body: member directories live underneath the one being deleted, so a satellite
			// left loaded would write its chunks back into a directory that no longer has a box behind it.
			runtime.dimensions().unloadFamily(instance.id());
			PrebuiltPlacement.deleteDirectory(dimensionDirectory);
		} catch (Exception exception) {
			markRecoveryRequired(instance, exception.getMessage());
			return new Rejected("Reset failed: " + exception.getMessage());
		}
		CompletableFuture<PrebuiltPlacement.Result> future = runtime.prebuiltPlacement().placeAsync(manifest,
				sourceDirectory, instance.dimensionKey(), dimensionDirectory, instance.id());
		long replacedAt = System.nanoTime();
		Diagnostics.trace(Channel.RESET, "prebuilt reset staging box={} directory={} (the box family was unloaded and deleted)",
				instance.id(), dimensionDirectory);
		future.whenComplete((result, error) -> runtime.server().execute(() -> {
			if (error != null) {
				Diagnostics.trace(Channel.RESET, "prebuilt reset staging failed box={} after {}ms", instance.id(),
						Diagnostics.millisSince(replacedAt));
				markRecoveryRequired(resetting, error.getMessage());
				return;
			}
			try {
				if (runtime.isStopping()) {
					throw new IllegalStateException("Server is stopping");
				}
				ServerLevel reloaded = runtime.dimensions().load(definition);
				BlockPos spawn = PrebuiltPlacement.worldSpawn(snapshot.spawn(), snapshot.anchor());
				String unsafe = SpawnSafety.unsafeReason(reloaded, spawn);
				if (unsafe != null) {
					throw new IllegalStateException("Reset scene spawn is not safe: " + unsafe);
				}
				String entry = BoxEntryTarget.unsafeEntryReason(reloaded, definition);
				if (entry != null) {
					throw new IllegalStateException("Box entry point is not safe: " + entry);
				}
				completeReset(instance, resetting, definition, snapshot);
				Diagnostics.trace(Channel.RESET, "prebuilt reset done box={} waited={}ms", instance.id(),
						Diagnostics.millisSince(replacedAt));
			} catch (Exception exception) {
				Diagnostics.trace(Channel.RESET, "prebuilt reset finalisation failed box={} after {}ms: {}", instance.id(),
						Diagnostics.millisSince(replacedAt), String.valueOf(exception));
				markRecoveryRequired(resetting, exception.getMessage());
			}
		}));
		return new Started(instance.id());
	}

	private void clearScene(ServerLevel level, SceneSelectionSnapshot snapshot) {
		BoundingBox box = new BoundingBox(
				snapshot.bounds().min().getX(), snapshot.bounds().min().getY(), snapshot.bounds().min().getZ(),
				snapshot.bounds().max().getX(), snapshot.bounds().max().getY(), snapshot.bounds().max().getZ());
		// This loop runs on the calling thread, which is the server thread, and it writes every cell of the box.
		// The trace exists because it is the reset step that can hold a tick for as long as the box is large, and
		// without a number next to it a stalled server and a slow disk read the same.
		long startedAt = System.nanoTime();
		var chunks = box.intersectingChunks().toList();
		long cells = (long) (box.maxX() - box.minX() + 1) * (box.maxY() - box.minY() + 1)
				* (box.maxZ() - box.minZ() + 1);
		for (var chunkPos : chunks) {
			ChunkAccess chunk = level.getChunk(chunkPos.x(), chunkPos.z(), ChunkStatus.FULL, true);
			// ChunkAccess.setBlockState masks x and z into the chunk, so a full-box loop handed to every
			// intersecting chunk would clear each one's whole 16x16 column instead of the scene bounds.
			int minX = Math.max(box.minX(), chunkPos.getMinBlockX());
			int maxX = Math.min(box.maxX(), chunkPos.getMaxBlockX());
			int minZ = Math.max(box.minZ(), chunkPos.getMinBlockZ());
			int maxZ = Math.min(box.maxZ(), chunkPos.getMaxBlockZ());
			for (int y = box.minY(); y <= box.maxY(); y++) {
				for (int x = minX; x <= maxX; x++) {
					for (int z = minZ; z <= maxZ; z++) {
						chunk.setBlockState(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState(), 3);
					}
				}
			}
		}
		List<Entity> entities = new ArrayList<>();
		level.getEntities(EntityTypeTest.forClass(Entity.class), entity -> box.isInside(entity.blockPosition()), entities);
		entities.forEach(Entity::discard);
		Diagnostics.trace(Channel.RESET, "scene cleared dimension={} chunks={} cells={} entitiesDiscarded={} took={}ms",
				level.dimension().identifier(), chunks.size(), cells, entities.size(), Diagnostics.millisSince(startedAt));
	}

	private Optional<BoxInstance> instanceFor(ResourceKey<Level> dimension) {
		return FamilyKeys.instanceOf(dimension).flatMap(runtime.boxes()::get);
	}

	/**
	 * Anyone standing anywhere in the box family, body or satellite. A reset that only looked at the body would
	 * clear the scene out from under a player who had just walked into the box's own nether, and the matching of a
	 * dimension key rather than a dimension means a satellite that is not loaded yet still counts as empty.
	 */
	private boolean hasPlayersInside(UUID id) {
		return runtime.dimensions().loadedFamily(id).stream().anyMatch(level -> !level.players().isEmpty());
	}

	private Path pendingPath(SceneSelectionSnapshot snapshot) throws IOException {
		return runtime.sceneCache().resolve(snapshot.cachePath()).resolveSibling("pending-reset.txt");
	}

	/**
	 * Whether a reset was recorded while somebody was still inside. A marker the disk cannot answer is read as no
	 * marker: the file is the durable queue, so refusing this one opportunistic trigger only postpones the refresh to
	 * the next departure or the recovery pass, whereas treating an unreadable file as a queued trigger would clear a
	 * scene whose author never allowed {@code on_empty}. The failure is logged because a marker that stays unreadable
	 * is an operator problem, not a transient one.
	 *
	 * <p>Stat with {@link Files#size} rather than {@link Files#exists}: {@code exists} answers {@code false} for
	 * "the disk refused to say", so a denied directory looks like a scene with no queued trigger and the log line
	 * below never appears. Measured on this machine with an {@code (OI)(CI)(RX)} deny for Everyone on the scene
	 * directory: {@code exists} returned {@code false} while {@code size}, {@code readString}, {@code getAttribute}
	 * and {@code newInputStream} all threw {@code AccessDeniedException}.</p>
	 */
	private boolean hasPending(SceneSelectionSnapshot snapshot) {
		try {
			Files.size(pendingPath(snapshot));
			return true;
		} catch (NoSuchFileException absent) {
			return false;
		} catch (IOException unreadable) {
			RogueEngine.LOGGER.error("Could not read the pending reset marker of scene {}, its queued trigger stays"
					+ " waiting", snapshot.cachePath(), unreadable);
			return false;
		}
	}

	private void writePending(SceneSelectionSnapshot snapshot, MapScene.RefreshTrigger trigger) throws IOException {
		AtomicFiles.writeAtomic(pendingPath(snapshot), trigger.getSerializedName().getBytes(StandardCharsets.UTF_8));
	}

	private void clearPending(SceneSelectionSnapshot snapshot) throws IOException {
		Files.deleteIfExists(pendingPath(snapshot));
	}

	private void markRecoveryRequired(BoxInstance instance, String reason) {
		// Nothing else carries the reason: BoxInstance has no field for it, so this is the only place an operator
		// can learn why the box needs recovery once the command echo has scrolled away.
		RogueEngine.LOGGER.error("Box {} is entering RECOVERY_REQUIRED: {}", instance.id(), reason);
		try {
			BoxInstance current = runtime.boxes().get(instance.id()).orElseThrow();
			BoxInstance recovery = current.withState(BoxState.RECOVERY_REQUIRED, current.stateVersion() + 1);
			runtime.journal().commit(recovery);
			var transitioned = runtime.boxes().transition(instance.id(), BoxState.RECOVERY_REQUIRED, current.stateVersion());
			if (transitioned instanceof BoxManager.Rejected rejected) {
				throw new IllegalStateException(rejected.reason());
			}
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Failed to mark scene reset for recovery: {}", instance.id(), exception);
		}
	}

	public enum Decision {
		RESET,
		PENDING,
		REJECT
	}

	public sealed interface ResetResult permits Started, Pending, Rejected {
	}

	public record Started(UUID id) implements ResetResult {
	}

	public record Pending(UUID id) implements ResetResult {
	}

	public record Rejected(String reason) implements ResetResult {
	}
}
