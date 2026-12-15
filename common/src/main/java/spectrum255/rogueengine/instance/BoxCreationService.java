package spectrum255.rogueengine.instance;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import com.mojang.serialization.JsonOps;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.dimension.BoxEntryTarget;
import spectrum255.rogueengine.dimension.DimensionService;
import spectrum255.rogueengine.dimension.FamilyKeys;
import spectrum255.rogueengine.lifecycle.ServerLifecycleHooks;
import spectrum255.rogueengine.map.MapPool;
import spectrum255.rogueengine.map.MapPoolCatalog;
import spectrum255.rogueengine.map.MapPoolCodec;
import spectrum255.rogueengine.map.MapPoolDrawService;
import spectrum255.rogueengine.map.MapPoolDrawState;
import spectrum255.rogueengine.map.MapScene;
import spectrum255.rogueengine.map.MapSceneCatalog;
import spectrum255.rogueengine.map.SceneCacheService;
import spectrum255.rogueengine.map.SceneResetService;
import spectrum255.rogueengine.map.SceneSelectionSnapshot;
import spectrum255.rogueengine.map.SelectionRequest;
import spectrum255.rogueengine.map.SpawnSafety;
import spectrum255.rogueengine.map.prebuilt.PrebuiltCompiler;
import spectrum255.rogueengine.map.prebuilt.PrebuiltManifest;
import spectrum255.rogueengine.map.prebuilt.PrebuiltPlacement;
import spectrum255.rogueengine.map.prebuilt.PrebuiltScheduler;
import spectrum255.rogueengine.map.prebuilt.PrebuiltSource;
import spectrum255.rogueengine.map.prebuilt.PrebuiltStatus;
import spectrum255.rogueengine.map.StructureScenePlacer;
import spectrum255.rogueengine.mixin.MinecraftServerAccessor;
import spectrum255.rogueengine.persistence.AtomicFiles;
import spectrum255.rogueengine.persistence.InstanceJournal;
import spectrum255.rogueengine.profile.BoxProfile;
import spectrum255.rogueengine.profile.EngineSettings;
import spectrum255.rogueengine.profile.ProfileCatalog;
import spectrum255.rogueengine.profile.ProfileSnapshot;
import spectrum255.rogueengine.profile.ResolvedBoxProfile;
import spectrum255.rogueengine.profile.WorldGenTemplate;
import spectrum255.rogueengine.profile.WorldGenTemplateCatalog;
import spectrum255.rogueengine.profile.WorldGenTemplateCodec;
import spectrum255.rogueengine.runtime.Diagnostics;
import spectrum255.rogueengine.runtime.DiagnosticsSettings.Channel;
import spectrum255.rogueengine.runtime.PerformanceMetrics;
import spectrum255.rogueengine.runtime.ServerRuntime;

public final class BoxCreationService {
	private final MinecraftServer server;
	private final BoxManager boxes;
	private final InstanceJournal journal;
	private final DimensionService dimensions;
	private final Supplier<EngineSettings> settings;

	public BoxCreationService(MinecraftServer server, BoxManager boxes, InstanceJournal journal,
			DimensionService dimensions, Supplier<EngineSettings> settings) {
		this.server = server;
		this.boxes = boxes;
		this.journal = journal;
		this.dimensions = dimensions;
		this.settings = settings;
	}

	public CreateResult create(Identifier profileId, String name) {
		return create(profileId, name, SelectionRequest.all());
	}

	public CreateResult create(Identifier profileId, String name, SelectionRequest selectionRequest) {
		return create(profileId, name, selectionRequest, null, null);
	}

	/**
	 * @param seedOverride freezes the draw for a queued retry, so the player gets the map they waited for
	 * @param requester    player to notify when a queued creation settles; null for console, blocks and functions
	 */
	public CreateResult create(Identifier profileId, String name, SelectionRequest selectionRequest,
			Long seedOverride, UUID requester) {
		return attempt(profileId, name, selectionRequest, seedOverride, requester, true)
				.orElseGet(() -> new Rejected("Prebuilt compile is still running"));
	}

	/**
	 * Retry path for the holding queue: never re-queues, an unfinished compile just leaves the entry waiting.
	 * Public because the queue is assembled in the runtime package.
	 */
	public Optional<CreateResult> runQueued(CreationQueue.DeferredCreation request) {
		return attempt(request.profileId(), request.name(), request.selection(), request.seed(),
				request.requester(), false);
	}

	private Optional<CreateResult> attempt(Identifier profileId, String name, SelectionRequest selectionRequest,
			Long seedOverride, UUID requester, boolean allowDefer) {
		if (!server.isSameThread()) {
			return Optional.of(new Rejected("Box creation must run on the server thread"));
		}
		// Count boxes, not dimensions: a family's satellites share one slot, because the limit is a limit on how
		// many scenes an operator keeps open, and a nether the box owns is part of that scene, not a second one.
		// FamilyKeys.instanceOf reads the owning UUID out of body and member alike and nothing for a foreign
		// dimension, so the same parse that names a family is what collapses it back to a single count.
		// Read the raw level table via the accessor, not server.levelKeys(): the C4 visibility mixin filters
		// levelKeys when hidden enumeration is on, and a quota that counted a filtered table would let an
		// operator open unlimited boxes precisely because each one hides itself from the count.
		long active = ((MinecraftServerAccessor) server).getLevels().keySet().stream()
				.map(FamilyKeys::instanceOf)
				.flatMap(Optional::stream)
				.distinct()
				.count();
		if (active >= settings.get().maxActiveInstances()) {
			return Optional.of(new Rejected("Active box limit reached: " + settings.get().maxActiveInstances()));
		}
		BoxProfileHolder profileHolder = ProfileCatalog.from(server.reloadableRegistries().lookup()).get(profileId)
				.map(BoxProfileHolder::new)
				.orElse(null);
		if (profileHolder == null) {
			return Optional.of(new Rejected("Unknown box profile: " + profileId));
		}
		String displayName = BoxManager.unwrapName(name);
		UUID id = UUID.randomUUID();
		long seed;
		try {
			seed = seedOverride != null ? seedOverride : SeedFactory.choose(profileHolder.profile.seed());
		} catch (Exception exception) {
			return Optional.of(new Rejected("Box preparation failed: " + exception.getMessage()));
		}
		BoxDefinition definition;
		MapPreparation mapPreparation = null;
		try {
			ResolvedBoxProfile resolved = ResolvedBoxProfile.resolve(profileHolder.profile, server.registryAccess(),
					server.reloadableRegistries().lookup(), seed);
			WorldGenTemplate mapTemplate = mapTemplate(profileHolder.profile);
			if (mapTemplate != null) {
				mapPreparation = prepareMap(id, seed, mapTemplate, selectionRequest, resolved);
				definition = BoxDefinition.capture(id, profileId, resolved, seed, server.registryAccess(),
						mapPreparation.snapshot());
			} else {
				definition = BoxDefinition.capture(id, profileId, resolved, seed, server.registryAccess());
			}
		} catch (CompilePendingException pending) {
			if (!allowDefer) {
				// The queue probed READY a moment ago; a compile that restarted in between just stays queued.
				return Optional.empty();
			}
			CreationQueue.DeferredCreation request = new CreationQueue.DeferredCreation(profileId, displayName,
					selectionRequest, seed, pending.cacheKey(), pending.sourceId(), requester);
			CreationQueue.OfferResult offered = runtime().creations().offer(request);
			if (offered instanceof CreationQueue.OfferRejected rejected) {
				return Optional.of(new Rejected(rejected.reason()));
			}
			RogueEngine.LOGGER.info("Box creation queued for {} while prebuilt {} compiles", displayName,
					pending.sourceId());
			return Optional.of(new Deferred(displayName, pending.sourceId(), CreationQueue.deadlineSeconds()));
		} catch (Exception exception) {
			// Keep the stack trace: box creation failures surface to players as a bare message, which made
			// loader-side regressions impossible to diagnose from the log alone.
			RogueEngine.LOGGER.error("Box creation failed for {}", id, exception);
			return Optional.of(new Rejected("Box preparation failed: " + exception.getMessage()));
		}

		// Preparation succeeded, so the name is reserved only now: a refusal above can no longer burn it.
		BoxManager.CreateResult registered = boxes.create(id, displayName);
		if (registered instanceof BoxManager.Rejected rejected) {
			return Optional.of(new Rejected(rejected.reason()));
		}
		BoxInstance instance = ((BoxManager.Created) registered).instance();
		try {
			journal.begin(instance, definition);
			journal.appendIntent(new InstanceJournal.WalRecord(UUID.randomUUID(), id, BoxState.CREATING, BoxState.ACTIVE,
					1, 2, "COMPLETE_CREATE", System.currentTimeMillis()));
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Box creation failed for {}", instance.id(), exception);
			markRecoveryRequired(instance, exception.getMessage());
			return Optional.of(new Rejected("Box preparation failed: " + exception.getMessage()));
		}

		ServerLevel level = null;
		// A creation the holding queue restarted is answered through the queue, and the drain can only report the
		// start: the box opens inside the staging callback, so the completion notice belongs there.
		Runnable onOpen = allowDefer ? () -> {
		} : () -> runtime().creations().announceOpened(requester, id, displayName);
		try {
			if (mapPreparation != null && mapPreparation.prebuilt() != null) {
				// The dimension must already hold the copied region files when vanilla opens it, so stage first
				// and create the level on the server thread once the copy settled.
				return Optional.of(startPrebuiltCreation(instance, definition, mapPreparation, onOpen));
			}
			level = dimensions.create(definition);
			if (mapPreparation != null) {
				return Optional.of(startMapPlacement(instance, definition, level, mapPreparation, onOpen));
			}
			commitActive(instance);
			return Optional.of(new Created(id));
		} catch (Exception exception) {
			if (level != null) {
				try {
					dimensions.unload(level);
				} catch (IOException unloadException) {
					exception.addSuppressed(unloadException);
				}
			}
			RogueEngine.LOGGER.error("Box dimension setup failed for {}", instance.id(), exception);
			markRecoveryRequired(instance, exception.getMessage());
			return Optional.of(new Rejected("Box creation failed: " + exception.getMessage()));
		}
	}

	/**
	 * Copies the shared compile into the (not yet created) dimension directory, then loads the level.
	 * Failures before the copy finishes leave no half loaded dimension to clean up.
	 */
	private CreateResult startPrebuiltCreation(BoxInstance instance, BoxDefinition definition,
			MapPreparation preparation, Runnable onOpen) {
		PrebuiltStage stage = preparation.prebuilt();
		ResourceKey<Level> dimensionKey = BoxInstance.dimensionKey(instance.id());
		Path dimensionDirectory = dimensions.directory(dimensionKey);
		CompletableFuture<PrebuiltPlacement.Result> future = runtime().prebuiltPlacement().placeAsync(
				stage.manifest(), stage.sourceDirectory(), dimensionKey, dimensionDirectory, instance.id());
		long stagingStartedAt = System.nanoTime();
		Diagnostics.trace(Channel.CREATION, "prebuilt staging started box={} source={} directory={}", instance.id(),
				stage.sourceDirectory(), dimensionDirectory);
		future.whenComplete((result, error) -> server.execute(() -> {
			if (error != null) {
				RogueEngine.LOGGER.error("Prebuilt staging failed for {}: {}", instance.id(), error.getMessage(), error);
				Diagnostics.trace(Channel.CREATION, "prebuilt staging failed box={} after {}ms", instance.id(),
						Diagnostics.millisSince(stagingStartedAt));
				markRecoveryRequired(instance, error.getMessage());
				return;
			}
			ServerLevel level = null;
			try {
				if (runtime().isStopping()) {
					throw new IllegalStateException("Server is stopping");
				}
				level = dimensions.create(definition);
				BlockPos spawn = PrebuiltPlacement.worldSpawn(preparation.snapshot().spawn(),
						preparation.snapshot().anchor());
				String unsafe = SpawnSafety.unsafeReason(level, spawn);
				if (unsafe != null) {
					throw new IllegalStateException("Prebuilt scene spawn is not safe: " + unsafe);
				}
				String entry = BoxEntryTarget.unsafeEntryReason(level, definition);
				if (entry != null) {
					throw new IllegalStateException("Box entry point is not safe: " + entry);
				}
				commitActive(instance);
				onOpen.run();
				Diagnostics.trace(Channel.CREATION, "prebuilt box ready box={} spawn={} waited={}ms", instance.id(), spawn,
						Diagnostics.millisSince(stagingStartedAt));
			} catch (Exception exception) {
				RogueEngine.LOGGER.error("Prebuilt box finalization failed for {}: {}", instance.id(),
						exception.getMessage(), exception);
				if (level != null) {
					failMapCreation(instance, level, exception.getMessage());
				} else {
					markRecoveryRequired(instance, exception.getMessage());
				}
			}
		}));
		return new Pending(instance.id());
	}

	private WorldGenTemplate mapTemplate(BoxProfile profile) {
		if (!(profile.generator() instanceof BoxProfile.TemplateGenerator templateGenerator)) {
			return null;
		}
		WorldGenTemplate template = WorldGenTemplateCatalog.from(server.reloadableRegistries().lookup())
				.get(templateGenerator.id()).orElse(null);
		return template != null && template.generatorKind().equals("map_pool") ? template : null;
	}

	private MapPreparation prepareMap(UUID instanceId, long seed, WorldGenTemplate template,
			SelectionRequest request, ResolvedBoxProfile resolved) throws IOException {
		MapPool pool = MapPoolCatalog.from(server.reloadableRegistries().lookup()).get(template.mapPoolId())
				.orElseThrow(() -> new IllegalArgumentException("Unknown map pool: " + template.mapPoolId()));
		String poolJson = MapPoolCodec.CODEC.encodeStart(JsonOps.INSTANCE, pool).result().orElseThrow().toString();
		String poolHash = ProfileSnapshot.sha256(poolJson);
		Path stateFile = mapPoolStateFile(template.mapPoolId());
		MapPoolDrawState persisted = MapPoolDrawService.loadState(stateFile, template.mapPoolId()).orElse(null);
		MapSceneCatalog scenes = MapSceneCatalog.from(server.reloadableRegistries().lookup());
		Map<Identifier, Set<Identifier>> tagScenes = new HashMap<>();
		Set<Identifier> tags = new HashSet<>(template.defaultSelection().tags());
		tags.addAll(request.tags());
		for (Identifier tag : tags) {
			tagScenes.put(tag, scenes.tagged(tag));
		}
		MapPoolDrawService.DrawResult draw = MapPoolDrawService.draw(pool, poolHash, seed, instanceId,
				template.mapPoolId(), template.defaultSelection(), request, tagScenes, persisted);
		MapScene scene = scenes.get(draw.selection().sceneId())
				.orElseThrow(() -> new IllegalArgumentException("Unknown map scene: " + draw.selection().sceneId()));
		// Asked here rather than at reset time because a scene over the ceiling is content the whole pool would keep
		// handing out: the box builds, plays, and then has every refresh refused, forever, at a number the map pack
		// cannot see. The slot is spent before the refusal, exactly as with a scene that fails to place, so the next
		// box draws past it - and it is spent before the scene blob is cached, so refusing leaves no orphan behind.
		Optional<String> unusable = SceneResetService.resetVolumeRefusal(
				scene.source().kind() == MapScene.SourceKind.PREBUILT, scene.bounds(),
				settings.get().maxSceneResetVolume());
		if (unusable.isPresent()) {
			MapPoolDrawService.saveState(stateFile, draw.nextState());
			throw new IllegalArgumentException(unusable.get());
		}
		SceneSelectionSnapshot snapshot;
		PrebuiltStage stage = null;
		if (scene.source().kind() == MapScene.SourceKind.PREBUILT) {
			// A prebuilt selection has no blob to cache: the shared instance level compile is copied into the
			// dimension instead, so refuse here while it is still running.
			stage = prebuiltStage(scene, resolved);
			snapshot = SceneSelectionSnapshot.capturePrebuilt(instanceId, draw.selection(), scene,
					stage.manifest().sourceHash(), stage.manifest().cacheKey());
		} else {
			SceneCacheService.CachedScene cached;
			if (scene.source().kind() == MapScene.SourceKind.SNAPSHOT) {
				var loaded = runtime().snapshots().load(scene.snapshotId())
						.orElseThrow(() -> new IllegalArgumentException("Unknown map snapshot: " + scene.snapshotId()));
				cached = runtime().sceneCache().cache(instanceId, scene.snapshotId(), loaded.content());
			} else {
				var structure = server.getStructureTemplateManager().get(scene.structureId())
						.orElseThrow(() -> new IllegalArgumentException(
								"Unknown map scene structure: " + scene.structureId()));
				ByteArrayOutputStream output = new ByteArrayOutputStream();
				NbtIo.writeCompressed(structure.save(new CompoundTag()), output);
				cached = runtime().sceneCache().cache(instanceId, scene.structureId(), output.toByteArray());
			}
			snapshot = SceneSelectionSnapshot.capture(instanceId, draw.selection(), scene, cached);
		}
		// The cursor moves with the draw, not with a finished placement. A scene that later fails to place is a scene
		// the next box would draw and fail the same way, and one box out of a pool is cheaper than a run of them.
		MapPoolDrawService.saveState(stateFile, draw.nextState());
		return new MapPreparation(snapshot, scene, pool, stage);
	}

	/** Resolves the imported area and its compile, holding the request while the background compile runs. */
	private PrebuiltStage prebuiltStage(MapScene scene, ResolvedBoxProfile resolved) throws IOException {
		PrebuiltScheduler scheduler = runtime().prebuilt();
		Identifier sourceId = scene.prebuiltId();
		PrebuiltSource source = scheduler.readSource(sourceId)
				.orElseThrow(() -> new IllegalArgumentException(
						"Prebuilt source was never imported: " + sourceId));
		String cacheKey = PrebuiltManifest.cacheKeyFor(source.sourceHash(), scene.anchor());
		PrebuiltCompiler compiler = scheduler.compiler();
		Optional<PrebuiltManifest> manifest = compiler.manifest(cacheKey);
		if (manifest.isEmpty()) {
			if (compiler.isQueued(cacheKey)) {
				throw new CompilePendingException(cacheKey, sourceId);
			}
			throw new IllegalArgumentException("Prebuilt scene " + sourceId
					+ " has not been compiled yet; run /rogueengine map prebuilt compile " + sourceId);
		}
		if (manifest.get().status() == PrebuiltStatus.COMPILING) {
			throw new CompilePendingException(cacheKey, sourceId);
		}
		runtime().prebuiltPlacement().rejectionReason(manifest.get()).ifPresent(reason -> {
			throw new IllegalArgumentException(reason);
		});
		// The compile keeps the source Y values, so a dimension type that is too short would silently clip
		// terrain. The measured extent in the manifest makes that a clear refusal instead.
		PrebuiltManifest ready = manifest.get();
		DimensionType dimensionType = resolved.dimensionType().value();
		int floor = dimensionType.minY();
		int ceiling = floor + dimensionType.height() - 1;
		int measuredBottom = ready.bounds().min().getY();
		int measuredTop = ready.bounds().max().getY();
		if (measuredBottom < floor) {
			throw new IllegalArgumentException("Prebuilt terrain starts at y=" + measuredBottom
					+ " but the box dimension begins at y=" + floor);
		}
		if (measuredTop > ceiling) {
			throw new IllegalArgumentException("Prebuilt terrain reaches y=" + measuredTop
					+ " but the box dimension ends at y=" + ceiling + "; raise the dimension type height by "
					+ (measuredTop - ceiling));
		}
		return new PrebuiltStage(ready, source.directory(scheduler.sourceRoot()));
	}

	private Path mapPoolStateFile(Identifier poolId) throws IOException {
		Path worldRoot = ((MinecraftServerAccessor) server).getStorageSource().getLevelPath(LevelResource.ROOT);
		// A registry name is free text within its character set, and "other:../../x" is a legal one. Composed
		// unchecked it writes the draw cursor anywhere on the volume the world folder can reach; an id that stays
		// inside the area but climbs out of its own namespace is worse, because it lands on another pool's file and
		// that file's ID mismatch then breaks creation for both.
		Path mapPools = worldRoot.resolve("data").resolve(RogueEngine.MOD_ID).resolve("map-pools");
		Path namespace = mapPools.resolve(poolId.getNamespace());
		Path file = namespace.resolve(poolId.getPath() + ".json");
		AtomicFiles.verifyContained(mapPools, file);
		AtomicFiles.verifyContained(namespace, file);
		return file;
	}

	private CreateResult startMapPlacement(BoxInstance instance, BoxDefinition definition, ServerLevel level,
			MapPreparation preparation, Runnable onOpen) throws IOException {
		Path source = runtime().sceneCache().resolve(preparation.snapshot().cachePath());
		long startedAt = System.nanoTime();
		Diagnostics.trace(Channel.CREATION, "map placement started box={} dimension={} source={} anchor={}",
				instance.id(), level.dimension().identifier(), preparation.scene().source().id(),
				preparation.snapshot().anchor());
		CompletableFuture<StructureScenePlacer.PlacementResult> future;
		if (preparation.scene().source().kind() == MapScene.SourceKind.SNAPSHOT) {
			future = runtime().snapshotPlacement().place(level, source, preparation.snapshot().sceneHash(),
					preparation.scene(), preparation.snapshot().anchor(), preparation.pool().budget());
		} else {
			future = runtime().scenePlacement().place(level, source, preparation.scene(),
					preparation.snapshot().anchor(), preparation.pool().budget());
		}
		future.whenComplete((result, error) -> server.execute(() -> {
			if (error != null) {
				RogueEngine.LOGGER.error("Map scene placement failed for {}: {}", instance.id(), error.getMessage(), error);
				Diagnostics.trace(Channel.CREATION, "map placement failed box={} after {}ms", instance.id(),
						Diagnostics.millisSince(startedAt));
				failMapCreation(instance, level, error.getMessage());
				return;
			}
			try {
				if (runtime().isStopping()) {
					throw new IllegalStateException("Server is stopping");
				}
				String unsafe = SpawnSafety.unsafeReason(level, result.spawn());
				if (unsafe != null) {
					throw new IllegalStateException("Map scene spawn is not safe: " + unsafe);
				}
				String entry = BoxEntryTarget.unsafeEntryReason(level, definition);
				if (entry != null) {
					throw new IllegalStateException("Box entry point is not safe: " + entry);
				}
				commitActive(instance);
				onOpen.run();
				Diagnostics.trace(Channel.CREATION, "map placement done box={} spawn={} waited={}ms", instance.id(),
						result.spawn(), Diagnostics.millisSince(startedAt));
			} catch (Exception exception) {
				RogueEngine.LOGGER.error("Map scene finalization failed for {}: {}", instance.id(), exception.getMessage(), exception);
				failMapCreation(instance, level, exception.getMessage());
			}
		}));
		return new Pending(instance.id());
	}

	private void failMapCreation(BoxInstance instance, ServerLevel level, String reason) {
		try {
			dimensions.unload(level);
		} catch (IOException exception) {
			RogueEngine.LOGGER.error("Failed to unload map box {}", instance.id(), exception);
		}
		markRecoveryRequired(instance, reason);
	}

	private void commitActive(BoxInstance instance) throws IOException {
		journal.commit(instance.withState(BoxState.ACTIVE, 2));
		BoxManager.TransitionResult transitioned = boxes.transition(instance.id(), BoxState.ACTIVE, 1);
		if (transitioned instanceof BoxManager.Rejected rejected) {
			throw new IllegalStateException(rejected.reason());
		}
		runtimeMetrics().recordCreate();
	}

	private PerformanceMetrics runtimeMetrics() {
		return runtime().metrics();
	}

	private ServerRuntime runtime() {
		return ServerLifecycleHooks.current(server);
	}

	private void markRecoveryRequired(BoxInstance instance, String reason) {
		try {
			if (journal.definition(instance.id()).isEmpty()) {
				// Nothing reached the catalog, so there is nothing to recover. Leaving a RECOVERY_REQUIRED
				// entry in memory only burned the name until the next restart.
				RogueEngine.LOGGER.error("Box {} failed before the catalog saw it and is abandoned: {}", instance.id(), reason);
				boxes.abandon(instance.id());
				return;
			}
			// The reason reaches the catalog nowhere else, so the transition is logged where it happens.
			RogueEngine.LOGGER.error("Box {} is entering RECOVERY_REQUIRED: {}", instance.id(), reason);
			BoxInstance recovery = instance.withState(BoxState.RECOVERY_REQUIRED, 2);
			journal.commit(recovery);
			boxes.transition(instance.id(), BoxState.RECOVERY_REQUIRED, 1);
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Failed to mark box {} for recovery: {}", instance.id(), reason, exception);
		}
	}

	public sealed interface CreateResult permits Created, Pending, Deferred, Rejected {
	}

	public record Created(UUID id) implements CreateResult {
	}

	public record Pending(UUID id) implements CreateResult {
	}

	/**
	 * The request is held until the compile finishes. It carries no box UUID: the id generated while probing is
	 * discarded with the probe, and the retry generates a fresh one.
	 */
	public record Deferred(String name, Identifier sourceId, long deadlineSeconds) implements CreateResult {
	}

	public record Rejected(String reason) implements CreateResult {
	}

	private record MapPreparation(SceneSelectionSnapshot snapshot, MapScene scene, MapPool pool,
			PrebuiltStage prebuilt) {
	}

	/**
	 * @param manifest the finished shared compile that will be copied
	 * @param sourceDirectory the imported area, which still owns the untranslated entity layer
	 */
	private record PrebuiltStage(PrebuiltManifest manifest, Path sourceDirectory) {
	}

	/** Signals that the shared compile is still running, so the whole request can be held instead of refused. */
	private static final class CompilePendingException extends RuntimeException {
		private final String cacheKey;
		private final Identifier sourceId;

		private CompilePendingException(String cacheKey, Identifier sourceId) {
			super("Prebuilt compile is still running: " + sourceId);
			this.cacheKey = cacheKey;
			this.sourceId = sourceId;
		}

		private String cacheKey() {
			return cacheKey;
		}

		private Identifier sourceId() {
			return sourceId;
		}
	}

	private record BoxProfileHolder(BoxProfile profile) {
	}
}
