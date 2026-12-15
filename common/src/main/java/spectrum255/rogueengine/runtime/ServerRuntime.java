package spectrum255.rogueengine.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.mixin.MinecraftServerAccessor;
import spectrum255.rogueengine.command.DestroyConfirmationService;
import spectrum255.rogueengine.dimension.BoxRuleStore;
import spectrum255.rogueengine.dimension.ChunkPreparationService;
import spectrum255.rogueengine.dimension.DimensionService;
import spectrum255.rogueengine.dimension.PortalRoutingService;
import spectrum255.rogueengine.dimension.PlayerAffiliationService;
import spectrum255.rogueengine.dimension.PlayerAffiliationStore;
import spectrum255.rogueengine.dimension.PlayerRespawnService;
import spectrum255.rogueengine.dimension.PlayerRespawnStore;
import spectrum255.rogueengine.instance.BoxCreationService;
import spectrum255.rogueengine.instance.BoxManager;
import spectrum255.rogueengine.instance.CreationQueue;
import spectrum255.rogueengine.inventory.PlayerInventoryService;
import spectrum255.rogueengine.map.MapSnapshotCatalog;
import spectrum255.rogueengine.map.PlayerSceneStateService;
import spectrum255.rogueengine.map.PlayerSceneStateStore;
import spectrum255.rogueengine.map.SceneCacheService;
import spectrum255.rogueengine.map.ScenePlacementService;
import spectrum255.rogueengine.map.SceneResetService;
import spectrum255.rogueengine.map.SnapshotPlacementService;
import spectrum255.rogueengine.map.prebuilt.PrebuiltManifest;
import spectrum255.rogueengine.map.prebuilt.PrebuiltPlacement;
import spectrum255.rogueengine.map.prebuilt.PrebuiltScheduler;
import spectrum255.rogueengine.inventory.PlayerInventoryStore;
import spectrum255.rogueengine.persistence.InstanceJournal;
import spectrum255.rogueengine.persistence.QuarantineService;
import spectrum255.rogueengine.profile.EngineSettings;

public final class ServerRuntime {
	private final MinecraftServer server;
	private final BoxManager boxes;
	private final InstanceJournal journal;
	private final DimensionService dimensions;
	private final ChunkPreparationService preparation;
	private final BoxCreationService creation;
	private final Supplier<EngineSettings> settings;
	private final DestroyConfirmationService confirmations;
	private final QuarantineService quarantine;
	private final PlayerInventoryService inventories;
	private final PlayerRespawnService respawns;
	private final PlayerAffiliationService affiliations;
	private final PortalRoutingService portalRouting;
	private final SceneCacheService sceneCache;
	private final ScenePlacementService scenePlacement;
	private final PlayerSceneStateService playerStates;
	private final SceneResetService sceneResets;
	private final MapSnapshotCatalog snapshots;
	private final SnapshotPlacementService snapshotPlacement;
	private final PrebuiltScheduler prebuilt;
	private final PrebuiltPlacement prebuiltPlacement;
	private final CreationQueue creations;
	private final MutationGate mutationGate = new MutationGate();
	private final PerformanceMetrics metrics;
	private final BoxRuleStore ruleStore;
	private final AtomicBoolean reloading = new AtomicBoolean();
	private final AtomicBoolean stopping = new AtomicBoolean();

	public ServerRuntime(MinecraftServer server, BoxManager boxes, InstanceJournal journal, DimensionService dimensions,
			ChunkPreparationService preparation, BoxCreationService creation, Supplier<EngineSettings> settings,
			DestroyConfirmationService confirmations, QuarantineService quarantine, PerformanceMetrics metrics,
			PlayerInventoryStore inventoryStore, BoxRuleStore ruleStore) {
		this.server = server;
		this.boxes = boxes;
		this.journal = journal;
		this.dimensions = dimensions;
		this.preparation = preparation;
		this.creation = creation;
		this.settings = settings;
		this.confirmations = confirmations;
		this.quarantine = quarantine;
		this.metrics = metrics;
		this.ruleStore = ruleStore;
		this.inventories = new PlayerInventoryService(this, inventoryStore);
		this.respawns = new PlayerRespawnService(this,
				new PlayerRespawnStore(inventoryStore.root().getParent().resolve("respawns")));
		this.affiliations = new PlayerAffiliationService(this,
				new PlayerAffiliationStore(inventoryStore.root().getParent().resolve("affiliations")));
		this.portalRouting = new PortalRoutingService(this);
		this.sceneCache = new SceneCacheService(inventoryStore.root().getParent());
		this.scenePlacement = new ScenePlacementService();
		this.playerStates = new PlayerSceneStateService(
				new PlayerSceneStateStore(this.sceneCache.root(), server.registryAccess()));
		// One instance for the whole world, because a departure is only noticed here and acted on at the end of the
		// tick, and a service rebuilt for every hook would lose what it queued.
		this.sceneResets = new SceneResetService(this);
		Path worldRoot = this.sceneCache.root().getParent().getParent();
		this.snapshots = new MapSnapshotCatalog(worldRoot, server.registryAccess(), id -> {
			Identifier resource = Identifier.fromNamespaceAndPath(id.getNamespace(),
					"rogueengine/map_snapshot/" + id.getPath() + ".nbt");
			try (InputStream input = server.getResourceManager().open(resource)) {
				return Optional.of(input.readAllBytes());
			} catch (IOException exception) {
				return Optional.empty();
			}
		});
		this.snapshotPlacement = new SnapshotPlacementService();
		// The prebuilt cache belongs to the instance rather than to this world, so the scheduler is the
		// process wide one that already started compiling at mod load.
		this.prebuilt = PrebuiltScheduler.instance();
		this.prebuiltPlacement = new PrebuiltPlacement(this.prebuilt.cacheRoot());
		this.creations = new CreationQueue(new CreationQueue.CompilerProbe() {
			@Override
			public boolean isQueued(String cacheKey) {
				return prebuilt.compiler().isQueued(cacheKey);
			}

			@Override
			public CreationQueue.Probe probe(String cacheKey) {
				return probePrebuilt(cacheKey);
			}
		}, request -> mutate(() -> creation.runQueued(request), Optional::empty), this::isStopping,
				this::notifyQueued);
	}

	public DestroyConfirmationService confirmations() {
		return confirmations;
	}

	public QuarantineService quarantine() {
		return quarantine;
	}

	public PlayerInventoryService inventories() {
		return inventories;
	}

	public PlayerRespawnService respawns() {
		return respawns;
	}

	public PlayerAffiliationService affiliations() {
		return affiliations;
	}

	public PortalRoutingService portalRouting() {
		return portalRouting;
	}

	public BoxRuleStore ruleStore() {
		return ruleStore;
	}

	public SceneCacheService sceneCache() {
		return sceneCache;
	}

	public ScenePlacementService scenePlacement() {
		return scenePlacement;
	}

	public PlayerSceneStateService playerStates() {
		return playerStates;
	}

	public SceneResetService sceneResets() {
		return sceneResets;
	}

	public MapSnapshotCatalog snapshots() {
		return snapshots;
	}

	public SnapshotPlacementService snapshotPlacement() {
		return snapshotPlacement;
	}

	public PrebuiltScheduler prebuilt() {
		return prebuilt;
	}

	public PrebuiltPlacement prebuiltPlacement() {
		return prebuiltPlacement;
	}

	public CreationQueue creations() {
		return creations;
	}

	public EngineSettings settings() {
		return settings.get();
	}

	public MinecraftServer server() {
		return server;
	}

	/**
	 * Where vanilla keeps the players. A box that unloads its dimensions has to know who is logged out inside them,
	 * and that answer only exists in these files.
	 */
	public Path playerDataDirectory() {
		return ((MinecraftServerAccessor) server).getStorageSource()
				.getLevelPath(LevelResource.PLAYER_DATA_DIR);
	}

	public BoxManager boxes() {
		return boxes;
	}

	public InstanceJournal journal() {
		return journal;
	}

	public DimensionService dimensions() {
		return dimensions;
	}

	public ChunkPreparationService preparation() {
		return preparation;
	}

	public BoxCreationService creation() {
		return creation;
	}

	public <T> T mutate(Supplier<T> action, Supplier<T> rejected) {
		if (isReloading() || isStopping() || !mutationGate.tryBegin()) {
			return rejected.get();
		}
		try {
			return action.get();
		} finally {
			mutationGate.end();
		}
	}

	public PerformanceMetrics metrics() {
		return metrics;
	}

	public boolean isReloading() {
		return reloading.get();
	}

	public boolean isStopping() {
		return stopping.get();
	}

	public void beginReload() {
		reloading.set(true);
	}

	public void endReload() {
		reloading.set(false);
	}

	/** Maps the on-disk compile state to the queue's four outcomes without leaking prebuilt types into it. */
	private CreationQueue.Probe probePrebuilt(String cacheKey) {
		try {
			Optional<PrebuiltManifest> manifest = prebuilt.compiler().manifest(cacheKey);
			if (manifest.isEmpty()) {
				return new CreationQueue.Probe(CreationQueue.State.MISSING,
						"prebuilt compile " + cacheKey + " disappeared from the cache");
			}
			PrebuiltManifest state = manifest.get();
			return switch (state.status()) {
				case READY -> new CreationQueue.Probe(CreationQueue.State.READY, "");
				case COMPILING -> new CreationQueue.Probe(CreationQueue.State.COMPILING, state.progress());
				case FAILED -> new CreationQueue.Probe(CreationQueue.State.FAILED,
						state.error().orElse("unknown cause"));
			};
		} catch (IOException exception) {
			return new CreationQueue.Probe(CreationQueue.State.FAILED,
					"prebuilt manifest unreadable: " + exception.getMessage());
		}
	}

	/** Only a player UUID is held across ticks; looking it up late avoids pinning a reconnecting player. */
	private void notifyQueued(UUID requester, String message) {
		if (requester != null) {
			ServerPlayer player = server.getPlayerList().getPlayer(requester);
			if (player != null) {
				player.sendSystemMessage(Component.literal(message));
				return;
			}
		}
		RogueEngine.LOGGER.info(message);
	}

	/**
	 * The per-tick work of the services this runtime owns, in the order they used to register with the loader.
	 * Being driven from here rather than registering themselves is what bounds their lifetime: the one platform
	 * listener walks the live runtimes, so when this object leaves that map its services stop ticking, instead of
	 * staying on the loader's event list for the rest of the JVM and keeping this world's server reachable.
	 */
	public void tickEnd() {
		preparation.tick();
		scenePlacement.tick();
		snapshotPlacement.tick();
		creations.tick();
		sceneResets.tick();
	}

	public void beginStop() {
		stopping.set(true);
		creations.clear();
	}
}
