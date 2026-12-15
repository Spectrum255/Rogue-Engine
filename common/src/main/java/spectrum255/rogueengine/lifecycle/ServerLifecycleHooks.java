package spectrum255.rogueengine.lifecycle;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.command.CommandPermissionsStore;
import spectrum255.rogueengine.command.DestroyConfirmationService;
import spectrum255.rogueengine.dimension.BoxAvailability;
import spectrum255.rogueengine.dimension.BoxRestoreOutcome;
import spectrum255.rogueengine.dimension.BoxRuleApplier;
import spectrum255.rogueengine.dimension.BoxRuleStore;
import spectrum255.rogueengine.dimension.BoxRuleViews;
import spectrum255.rogueengine.dimension.ChunkPreparationService;
import spectrum255.rogueengine.dimension.DimensionSeeds;
import spectrum255.rogueengine.dimension.DimensionService;
import spectrum255.rogueengine.dimension.IsolationPolicy;
import spectrum255.rogueengine.instance.BoxCreationService;
import spectrum255.rogueengine.instance.BoxInstance;
import spectrum255.rogueengine.instance.BoxManager;
import spectrum255.rogueengine.instance.BoxState;
import spectrum255.rogueengine.inventory.PlayerInventoryStore;
import spectrum255.rogueengine.map.MapSceneCatalog;
import spectrum255.rogueengine.map.prebuilt.PrebuiltScheduler;
import spectrum255.rogueengine.mixin.MinecraftServerAccessor;
import spectrum255.rogueengine.persistence.AtomicFiles;
import spectrum255.rogueengine.persistence.InstanceJournal;
import spectrum255.rogueengine.persistence.QuarantineService;
import spectrum255.rogueengine.platform.PlatformAdapter;
import spectrum255.rogueengine.profile.DataPackReloadListener;
import spectrum255.rogueengine.profile.EngineSettings;
import spectrum255.rogueengine.runtime.Diagnostics;
import spectrum255.rogueengine.runtime.PerformanceMetrics;
import spectrum255.rogueengine.runtime.ServerRuntime;

public final class ServerLifecycleHooks {
	private static final Map<MinecraftServer, ServerRuntime> RUNTIMES = new ConcurrentHashMap<>();

	/** Only leftovers a dead writer abandoned are reclaimed; a live atomic write keeps its temporary for microseconds. */
	private static final long ORPHAN_TMP_MAX_AGE_MILLIS = 60L * 60L * 1000L;
	private static DataPackReloadListener settingsListener;

	private ServerLifecycleHooks() {
	}

	public static void register(DataPackReloadListener listener) {
		settingsListener = listener;
		PlatformAdapter platform = RogueEngine.platform();
		platform.onPlayerJoin(ServerLifecycleHooks::onJoin);
		platform.onPlayerLeave(ServerLifecycleHooks::onLeave);
		platform.onPlayerRespawn((oldPlayer, newPlayer, alive) -> {
			ServerRuntime runtime = current(newPlayer.level().getServer());
			runtime.inventories().afterRespawn(newPlayer, alive);
			runtime.respawns().afterDimensionTransition(newPlayer);
			// A respawn moves the player without any teleport this mod intercepts, so the only way the claim can
			// be brought in line with where they actually woke up is to ask directly.
			runtime.affiliations().revalidate(newPlayer);
		});
		// One listener for the whole JVM, dispatching through the live runtimes: a service that registered itself
		// would stay on the loader's event list after its world stopped, keeping that server and every level it
		// holds reachable, and would tick a world that no longer exists on the next one.
		platform.onServerTickEnd(() -> {
			for (ServerRuntime runtime : RUNTIMES.values()) {
				runtime.tickEnd();
			}
		});
		platform.onServerStarting(ServerLifecycleHooks::starting);
		platform.onServerStopping(ServerLifecycleHooks::stopping);
		platform.onServerStopped(server -> {
			DimensionSeeds.clear();
			// Same lifecycle as the seed table: a view outliving its world would be handed to the next server.
			BoxRuleViews.clear();
			// And the same for the boxes that stayed out and the players waiting to be walked back.
			BoxAvailability.clearAll();
			RepatriationQueue.clearAll();
			// The isolation hidden-set is a projection of this world's boxes; carrying it to the next server would
			// hide a stale key before that server has opened anything, and the enabled flag must not leak either.
			IsolationPolicy.reset();
			RUNTIMES.remove(server);
		});
		platform.onStartDataPackReload(server -> {
			ServerRuntime runtime = RUNTIMES.get(server);
			if (runtime != null) {
				runtime.beginReload();
			}
		});
		platform.onEndDataPackReload((server, success) -> {
			ServerRuntime runtime = RUNTIMES.get(server);
			if (runtime != null) {
				runtime.endReload();
			}
			// Outside the success branch: a failed data pack reload leaves the permissions file untouched,
			// so re-reading it only confirms the current levels and must not be skipped along with the
			// prebuilt scan.
			CommandPermissionsStore.instance().reload();
			// updateConfig already ran inside the settings listener; refresh the box half now that the level table
			// reflects any reload-driven change, so enabling isolation on a running server starts hiding live boxes.
			IsolationPolicy.refresh(server);
			if (success) {
				scanPrebuiltScenes(server);
				retryUnavailable(server);
			}
		});
	}

	/**
	 * Second chance for the boxes that stayed out: a data pack reload may have brought back the data they were
	 * frozen with, so try to load them again. Fail soft, because a reload that cannot heal a box must still finish.
	 */
	private static void retryUnavailable(MinecraftServer server) {
		try {
			ServerRuntime runtime = RUNTIMES.get(server);
			if (runtime == null) {
				return;
			}
			for (BoxRestoreOutcome.Skipped skip : BoxAvailability.all()) {
				BoxInstance instance = runtime.boxes().get(skip.instanceId()).orElse(null);
				if (instance != null && instance.state().keepsDimensionClosed()) {
					// Archived while its dimension stayed out, which the archive path allows on purpose. Reopening
					// the level here would give a retired box a world that nothing unloads again, and the mark has
					// to stay: it is what makes restore() refuse to push a data-less box into recovery.
					RogueEngine.LOGGER.info("Box {} stays out after the data pack reload: its state is {}",
							skip.instanceId(), instance.state());
					continue;
				}
				var definition = runtime.journal().definition(skip.instanceId()).orElse(null);
				if (definition == null) {
					continue;
				}
				BoxRestoreOutcome outcome = BoxRestoreOutcome.attempt(definition,
						() -> runtime.dimensions().load(definition).dimension());
				if (outcome instanceof BoxRestoreOutcome.Skipped failed) {
					BoxAvailability.mark(failed);
					RogueEngine.LOGGER.warn("Box {} is still unavailable after the data pack reload: {}",
							skip.instanceId(), failed.reason());
					continue;
				}
				BoxAvailability.clear(skip.instanceId());
				RepatriationQueue.clear(skip.instanceId());
				RogueEngine.LOGGER.info("Box {} dimension restored after datapack reload", skip.instanceId());
			}
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Could not retry the unavailable Rogue Engine boxes", exception);
		}
	}

	/**
	 * Second prebuilt trigger: once the data packs are in, the declared PREBUILT scenes can be resolved.
	 * A failure here must never break the reload, so it is reported and ignored; the caches simply stay
	 * missing and creation will refuse with the usual progress message.
	 */
	private static void scanPrebuiltScenes(MinecraftServer server) {
		try {
			PrebuiltScheduler.ScanResult result = PrebuiltScheduler.instance()
					.scanDeclaredScenes(MapSceneCatalog.from(server.reloadableRegistries().lookup()));
			if (result.submitted() > 0 || !result.unresolved().isEmpty()) {
				RogueEngine.LOGGER.info("Prebuilt scan: {} queued, {} already ready, {} unresolved {}", result.submitted(),
						result.alreadyReady(), result.unresolved().size(), result.unresolved());
			}
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Could not scan the prebuilt scenes of the loaded data packs", exception);
		}
	}

	public static ServerRuntime current(MinecraftServer server) {
		ServerRuntime runtime = RUNTIMES.get(server);
		if (runtime == null) {
			throw new IllegalStateException("Rogue Engine runtime is not initialized");
		}
		return runtime;
	}

	/**
	 * The live runtime for a server, or null while there is none. A hook on a vanilla method that also runs before
	 * {@code SERVER_STARTING} and during shutdown has to ask rather than assume, because throwing inside a vanilla
	 * call chain turns a moment when this mod has nothing to say into a crash.
	 */
	public static ServerRuntime existing(MinecraftServer server) {
		return RUNTIMES.get(server);
	}

	private static void onJoin(ServerPlayer player) {
		ServerRuntime runtime = current(player.level().getServer());
		runtime.inventories().recoverOnJoin(player);
		runtime.respawns().recoverOnJoin(player);
		runtime.affiliations().recoverOnJoin(player);
		try {
			var definition = runtime.inventories().definitionFor(player.level().dimension());
			runtime.playerStates().recoverOnJoin(
					new spectrum255.rogueengine.map.VanillaPlayerSceneStateAccess(player),
					definition == null ? null : definition.sceneSnapshot());
		} catch (Exception exception) {
			// Not a disconnect. This block's own failure is a missing convenience - the player keeps the body the
			// world file gave them - while a kick makes it permanent: an unreadable, oversized or foreign state file
			// under a `player_reset: full` scene refuses the same join on every retry, so one damaged record locks
			// a player out of the server. And the kick never protected anything anyway; the only window where the
			// body is half-restored is the write that follows the apply, and disconnecting then saves exactly that
			// body to disk. The ledger keeps the old reset count, so the next join tries again.
			RogueEngine.LOGGER.error("Could not restore player scene state for {}", player.getUUID(), exception);
			player.sendSystemMessage(Component.literal("Your box survival state could not be restored this time;"
					+ " the server log has the reason."));
		}
		// The player was already dropped into the overworld by vanilla, at the coordinates they had inside the box.
		// Moving them to a safe spot has to wait for the next tick, exactly like the orphaned inventory session.
		// Settling the respawn records goes after the walk-back, which reads the record it is standing on.
		runtime.server().schedule(runtime.server().wrapRunnable(() -> {
			repatriateIfPending(player, runtime);
			runtime.respawns().settlePendingReturns(player);
		}));
	}

	/**
	 * The three pieces of bookkeeping a departure leaves behind, each on its own. Neither platform wrapper catches,
	 * so anything thrown here lands in the middle of the disconnect path: the player can stay listed as still inside
	 * the box, which makes every later archive and on-empty reset refuse them, and the passes that had not run yet
	 * are lost for this session. The reset leg only queues a check now, so the one disk read it does has moved to the
	 * end of the tick, and the other two drop map entries; they are wrapped so that a failure does not stay true
	 * quietly. The join steps are deliberately left uncontained: they read
	 * and rewrite the same records in a fixed order, so carrying on after one fails would let the next act on a
	 * half-settled player, whereas a throw during entry simply leaves the records on disk for the next join to retry.
	 */
	private static void onLeave(ServerPlayer player) {
		ServerRuntime runtime = RUNTIMES.get(player.level().getServer());
		if (runtime == null) {
			RogueEngine.LOGGER.error("Skipping Rogue Engine leave handling for {}: runtime is not initialized",
					player.getUUID());
			return;
		}
		try {
			runtime.inventories().forget(player);
		} catch (RuntimeException exception) {
			RogueEngine.LOGGER.error("Could not settle the box inventory handoff of {}", player.getUUID(), exception);
		}
		try {
			// The claim outlives the session on purpose: a player who logs out in the shared nether is still on
			// that box's errand when they come back, and the join check is what decides whether it still stands.
			runtime.affiliations().release(player);
		} catch (RuntimeException exception) {
			RogueEngine.LOGGER.error("Could not release the box affiliation claim of {}", player.getUUID(), exception);
		}
		try {
			runtime.sceneResets().onPlayerLeave(player);
		} catch (RuntimeException exception) {
			RogueEngine.LOGGER.error("Could not queue the on-empty reset check for {} leaving {}", player.getUUID(),
					player.level().dimension().identifier(), exception);
		}
	}

	/**
	 * Walks a player who logged out inside a box that is no longer reachable back to a safe spot outside it. The
	 * message goes out first, because a missing fallback dimension or a rejected teleport must still leave the player
	 * knowing what happened.
	 */
	private static void repatriateIfPending(ServerPlayer player, ServerRuntime runtime) {
		Optional<UUID> pending = RepatriationQueue.dequeue(player.getUUID());
		if (pending.isEmpty()) {
			return;
		}
		UUID instanceId = pending.get();
		String boxName = runtime.boxes().get(instanceId).map(BoxInstance::name).orElse(instanceId.toString());
		player.sendSystemMessage(Component.literal("You were returned to the world outside your box: \"" + boxName
				+ "\" " + strandedReason(runtime, instanceId) + "."));
		RogueEngine.LOGGER.warn("Repatriating player {} from box {}: {}", player.getUUID(), instanceId,
				strandedReason(runtime, instanceId));
		try {
			TeleportTransition transition = runtime.respawns().forcedReturnTransition(player);
			ServerLevel level = transition.newLevel();
			runtime.preparation().prepare(player, level, BlockPos.containing(transition.position()),
					runtime.settings().preloadRadius(), true, spawn -> {
						try {
							runtime.inventories().beginTeleport(player, level.dimension());
							ServerPlayer moved = player.teleport(new TeleportTransition(level,
									Vec3.atBottomCenterOf(spawn), Vec3.ZERO, transition.yRot(), transition.xRot(),
									TeleportTransition.DO_NOTHING));
							if (moved == null) {
								RogueEngine.LOGGER.warn("Repatriation teleport for {} was rejected by the server",
										player.getUUID());
							}
						} catch (Exception exception) {
							RogueEngine.LOGGER.error("Repatriation teleport failed for {}", player.getUUID(), exception);
						}
					});
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Could not repatriate player {} from box {}", player.getUUID(), instanceId,
					exception);
		}
	}

	/**
	 * Why the box could not keep the player. A booking is made both by the boot restore, where the profile data is
	 * genuinely missing, and by an archive or a destroy, where the box was closed on purpose - telling those apart
	 * is the difference between "ask your operator" and "nothing went wrong".
	 */
	private static String strandedReason(ServerRuntime runtime, UUID instanceId) {
		BoxState state = runtime.boxes().get(instanceId).map(BoxInstance::state).orElse(null);
		if (state == BoxState.DESTROYED || state == BoxState.DESTROY_PENDING) {
			return "has been destroyed";
		}
		if (state == BoxState.ARCHIVED || state == BoxState.ARCHIVING || state == BoxState.RECOVERY_REQUIRED) {
			return "is archived and closed";
		}
		if (BoxAvailability.isUnavailable(instanceId)) {
			return "could not be loaded because its profile data is missing";
		}
		return "is no longer open";
	}

	public static void restoreDimensions(MinecraftServer server) {
		ServerRuntime runtime = RUNTIMES.get(server);
		if (runtime == null) {
			// Fired from a Mixin at createLevels TAIL. Throwing here would take the whole server down, so
			// report and skip: the boxes are still in the journal and recover on the next successful start.
			RogueEngine.LOGGER.error("Skipping Rogue Engine dimension restore: runtime is not initialized");
			return;
		}
		// Before anything can read them: the respawn records on disk are the only proof of which box a player had
		// stepped out of, and the index over them has to exist before the first join or the first restore.
		runtime.respawns().recoverFromStore();
		for (BoxInstance instance : runtime.boxes().all()) {
			try {
				finishRestoreOfBox(runtime, instance);
			} catch (RuntimeException exception) {
				// The same rule that guards a missing runtime above: this runs at createLevels TAIL, so an exception
				// that leaves this method is a server that does not start. One box whose journal write or state
				// promotion failed keeps the state it had on disk, which the next start retries, and it must not
				// cost every other box the interrupted-operation pass and the repatriation queue at the end.
				RogueEngine.LOGGER.error("Could not finish the startup restore of Rogue Engine box {} ({}), which "
						+ "stays in {}", instance.name(), instance.id(), instance.state(), exception);
			}
		}
		recoverInterruptedOperations(runtime).ifPresent(tracked -> recoverUntrackedTransientStates(runtime, tracked));
		queueRepatriations(server);
	}

	/**
	 * The bookkeeping that follows a dimension load for one box: an archive that was cut off is completed, and a
	 * box found mid-restore is promoted to active. Either half is allowed to fail by throwing - the caller contains
	 * it per box - because the journal and the in-memory manager must agree before players are pointed at the world.
	 */
	private static void finishRestoreOfBox(ServerRuntime runtime, BoxInstance instance) {
		if (instance.state() == BoxState.ARCHIVING) {
			if (!restoreDimension(runtime, instance)) {
				return;
			}
			// The whole family rather than the body alone: an archive that was interrupted after a satellite had
			// been created must leave nothing loaded behind, or the box still reads as running to everything
			// that asks who is inside it.
			try {
				runtime.dimensions().unloadFamily(instance.id());
			} catch (IOException exception) {
				throw new IllegalStateException("Failed to finish interrupted archive for " + instance.id(), exception);
			}
			var updated = instance.withState(BoxState.ARCHIVED, instance.stateVersion() + 1);
			try {
				runtime.journal().commit(updated);
			} catch (IOException exception) {
				throw new IllegalStateException("Failed to commit archived box " + instance.id(), exception);
			}
			var result = runtime.boxes().transition(instance.id(), BoxState.ARCHIVED, instance.stateVersion());
			if (result instanceof BoxManager.Rejected rejected) {
				throw new IllegalStateException(rejected.reason());
			}
			return;
		}
		if (instance.state() == BoxState.ACTIVE || instance.state() == BoxState.RESTORING
				|| instance.state() == BoxState.RESETTING) {
			if (!restoreDimension(runtime, instance)) {
				return;
			}
			if (instance.state() == BoxState.RESTORING) {
				var updated = instance.withState(BoxState.ACTIVE, instance.stateVersion() + 1);
				try {
					runtime.journal().commit(updated);
				} catch (IOException exception) {
					throw new IllegalStateException("Failed to commit restored box " + instance.id(), exception);
				}
				var result = runtime.boxes().transition(instance.id(), BoxState.ACTIVE, instance.stateVersion());
				if (result instanceof BoxManager.Rejected rejected) {
					throw new IllegalStateException(rejected.reason());
				}
			}
		}
	}

	/**
	 * Remembers who logged out inside a box that stayed out, so the join hook can walk them back to the fallback
	 * dimension. Purely additive and fail soft: a player data directory that cannot be read only costs the
	 * repatriation, never the boot.
	 */
	private static void queueRepatriations(MinecraftServer server) {
		try {
			Collection<BoxRestoreOutcome.Skipped> unavailable = BoxAvailability.all();
			if (unavailable.isEmpty()) {
				return;
			}
			ServerRuntime runtime = current(server);
			for (BoxRestoreOutcome.Skipped skip : unavailable) {
				// The family rather than the body alone: a player who logged out in the box's own nether is stranded
				// exactly as badly as one who logged out on its surface.
				int stranded = RepatriationQueue.bookStrandedPlayers(runtime, skip.instanceId());
				if (stranded > 0) {
					RogueEngine.LOGGER.info("Queued repatriation for {} player(s) of unavailable box {}", stranded,
							skip.instanceId());
				}
			}
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Could not queue the players of the unavailable Rogue Engine boxes", exception);
		}
	}

	/**
	 * Brings one box dimension back, or reports why it stays out. A single box must never take the whole world down,
	 * so a missing definition, an undecodable frozen profile and a failing level construction all end the same way:
	 * the box is marked unavailable, the reason is logged, and the restore walks on to the next box.
	 */
	private static boolean restoreDimension(ServerRuntime runtime, BoxInstance instance) {
		var definition = runtime.journal().definition(instance.id()).orElse(null);
		if (definition == null) {
			BoxAvailability.mark(new BoxRestoreOutcome.Skipped(instance.id(),
					Identifier.fromNamespaceAndPath(RogueEngine.MOD_ID, "missing"), instance.dimensionKey(),
					"journal definition is missing"));
			RogueEngine.LOGGER.error("Skipping Rogue Engine box {} ({}) on restore: journal definition is missing",
					instance.name(), instance.id());
			return false;
		}
		BoxRestoreOutcome outcome = BoxRestoreOutcome.attempt(definition,
				() -> runtime.dimensions().load(definition).dimension());
		if (outcome instanceof BoxRestoreOutcome.Skipped skipped) {
			BoxAvailability.mark(skipped);
			RogueEngine.LOGGER.error("Skipping Rogue Engine box {} ({}) on restore: {}", instance.name(), instance.id(),
					skipped.reason());
			return false;
		}
		return true;
	}

	public static void recoverNow(MinecraftServer server) {
		recoverInterruptedOperations(current(server));
	}

	private static Optional<Set<UUID>> recoverInterruptedOperations(ServerRuntime runtime) {
		Set<UUID> tracked = new HashSet<>();
		try {
			for (var operation : runtime.journal().loadForRecovery().pendingOperations()) {
				tracked.add(operation.instanceId());
				try {
					recoverOperation(runtime, operation);
				} catch (Exception exception) {
					// One unfinished operation must not stop the others, and it is not a profile problem, so the box
					// stays available: only the failure is reported.
					RogueEngine.LOGGER.error("Could not recover interrupted operation {} for box {}",
							operation.operationId(), operation.instanceId(), exception);
				}
			}
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Could not read the interrupted Rogue Engine operations", exception);
			// A log that cannot be read says nothing about which boxes it covers, so the caller must not sweep.
			return Optional.empty();
		}
		try {
			runtime.quarantine().purgeExpired();
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Could not purge expired quarantine entries", exception);
		}
		return Optional.of(tracked);
	}

	/**
	 * Finishes the boxes a transient state was committed for but no operation record backs any more. A reset commits
	 * its RESETTING flip before it clears and places the scene, and a commit checkpoints the log, so a process that
	 * died between the two leaves a state the record-driven pass above can never reach.
	 *
	 * <p>Only the boot pass calls this. Nothing of the mod's own is in flight that early, while mid-session a
	 * placement for the same box may still be running and re-driving it would stack a second one on the region -
	 * which is why the command entry point leaves the sweep alone.</p>
	 */
	private static void recoverUntrackedTransientStates(ServerRuntime runtime, Set<UUID> tracked) {
		for (BoxInstance instance : runtime.boxes().all()) {
			if (tracked.contains(instance.id())) {
				continue;
			}
			UntrackedRecoveryPolicy.Action action = UntrackedRecoveryPolicy.actionFor(instance.state());
			if (action == UntrackedRecoveryPolicy.Action.NONE) {
				continue;
			}
			try {
				if (action == UntrackedRecoveryPolicy.Action.REDRIVE_RESET) {
					RogueEngine.LOGGER.warn("Box {} is stuck in {} with no operation record: re-driving the reset",
							instance.id(), instance.state());
					runtime.sceneResets().recover(instance.id());
				} else {
					RogueEngine.LOGGER.warn("Box {} is stuck in {} with no operation record: awaiting recovery",
							instance.id(), instance.state());
					markRecoveryRequired(runtime, instance);
				}
			} catch (Exception exception) {
				// A box nobody can finish is still a box the operator has to see, and one of them must not stop the
				// rest of the sweep.
				RogueEngine.LOGGER.error("Could not recover untracked box {} in state {}", instance.id(),
						instance.state(), exception);
			}
		}
	}

	private static void markRecoveryRequired(ServerRuntime runtime, BoxInstance instance) throws IOException {
		BoxInstance recovery = instance.withState(BoxState.RECOVERY_REQUIRED, instance.stateVersion() + 1);
		runtime.journal().commit(recovery);
		var transitioned = runtime.boxes().transition(instance.id(), BoxState.RECOVERY_REQUIRED,
				instance.stateVersion());
		if (transitioned instanceof BoxManager.Rejected rejected) {
			throw new IOException("Could not mark box " + instance.id() + " for recovery: " + rejected.reason());
		}
	}

	private static void recoverOperation(ServerRuntime runtime, InstanceJournal.WalRecord operation) throws IOException {
		BoxInstance current = runtime.boxes().get(operation.instanceId()).orElse(null);
		if (current == null) {
			return;
		}
		if (current.state() == BoxState.RESETTING || operation.recoveryAction().equals("COMPLETE_RESET")) {
			runtime.sceneResets().recover(current.id());
			return;
		}
		if (operation.recoveryAction().equals("COMPLETE_DESTROY")) {
			var storage = ((MinecraftServerAccessor) runtime.server()).getStorageSource();
			Path source = storage.getDimensionPath(current.dimensionKey());
			runtime.quarantine().recover(operation.operationId(), operation.instanceId(), source);
			runtime.quarantine().quarantineInventories(operation.operationId(), operation.instanceId(),
					runtime.inventories().storeRoot());
			runtime.quarantine().quarantineScenes(operation.operationId(), operation.instanceId(),
					runtime.sceneCache().root().resolve("scenes"));
			// Fourth piece of the same operation, so the boot path ships what the live path ships: this one is a
			// move, so skipping it left the override file of a destroyed box in the live store for good (the
			// quarantine expires, an orphan does not) and its operation folder without a rule manifest.
			runtime.quarantine().quarantineRuleOverrides(operation.operationId(), operation.instanceId(),
					runtime.ruleStore().root());
			BoxInstance destroyed = current.withState(BoxState.DESTROYED, current.stateVersion() + 1);
			runtime.journal().commit(destroyed);
			runtime.boxes().transition(current.id(), BoxState.DESTROYED, current.stateVersion());
			// Same salvage as a live destroy. Nobody is online during boot recovery, so this normally only logs
			// the retained count; it is here so both destroy paths hand the player's half back identically.
			runtime.inventories().returnSessionsOfDestroyedBox(current.id());
		} else if (current.state() == BoxState.CREATING) {
			BoxInstance recovery = current.withState(BoxState.RECOVERY_REQUIRED, current.stateVersion() + 1);
			runtime.journal().commit(recovery);
			runtime.boxes().transition(current.id(), BoxState.RECOVERY_REQUIRED, current.stateVersion());
		}
	}

	private static void starting(MinecraftServer server) {
		// Fail closed internally, so this can never take the server down, and it must run before any
		// command can be parsed because the level gates read the live store.
		CommandPermissionsStore.create(CommandPermissionsStore.defaultFile());
		// Read before anything can be created, so the first box of a boot is already narrated when the operator
		// turned background logging on.
		Diagnostics.create(Diagnostics.defaultFile());
		try {
			var storage = ((MinecraftServerAccessor) server).getStorageSource();
			Path worldRoot = storage.getLevelPath(LevelResource.ROOT);
			InstanceJournal journal = new InstanceJournal(worldRoot
					.resolve("data").resolve(RogueEngine.MOD_ID));
			BoxManager boxes = new BoxManager(journal.initialSnapshot().instances().values());
			// The runtime and the dimension service below both need this directory, so the store is created once
			// here instead of having the same path derived from the world root in two places.
			BoxRuleStore ruleStore = new BoxRuleStore(worldRoot.resolve("data").resolve(RogueEngine.MOD_ID)
					.resolve("rules"));
			DimensionService dimensions = new DimensionService(server, new BoxRuleApplier(ruleStore));
			PerformanceMetrics metrics = new PerformanceMetrics();
			ChunkPreparationService preparation = new ChunkPreparationService(settingsListener::current, metrics);
			BoxCreationService creation = new BoxCreationService(server, boxes, journal, dimensions, settingsListener::current);
			EngineSettings settings = settingsListener.current();
			DestroyConfirmationService confirmations = new DestroyConfirmationService(System::currentTimeMillis,
					settings.destroyConfirmationTtlSeconds() * 1000L);
			QuarantineService quarantine = new QuarantineService(worldRoot,
					settings.quarantineRetentionDays(), System::currentTimeMillis);
			PlayerInventoryStore inventoryStore = new PlayerInventoryStore(worldRoot.resolve("data")
					.resolve(RogueEngine.MOD_ID).resolve("inventories"));
			RUNTIMES.put(server, new ServerRuntime(server, boxes, journal, dimensions, preparation, creation,
					settingsListener::current, confirmations, quarantine, metrics, inventoryStore, ruleStore));
			// A kill between an atomic write and its move strands *.tmp-<uuid> next to the real file, and nothing but
			// a manual tree walk ever removes them. Failing here must not stop the server from starting.
			try {
				int reclaimed = AtomicFiles.reclaimStaleTemporaries(worldRoot.resolve("data").resolve(RogueEngine.MOD_ID),
						ORPHAN_TMP_MAX_AGE_MILLIS);
				if (reclaimed > 0) {
					RogueEngine.LOGGER.warn("Reclaimed {} abandoned temporary file(s) under {}", reclaimed,
							worldRoot.resolve("data").resolve(RogueEngine.MOD_ID).getFileName());
				}
			} catch (Exception exception) {
				RogueEngine.LOGGER.warn("Could not sweep abandoned temporary files", exception);
			}
			// A kill between writeStaged and commitStaged strands a <instance>.pending-<seq> beside the live record.
			// Nothing reads those, and the same one-hour grace that guards .tmp- leftovers applies: a staging file
			// lives for microseconds, so an old one belongs to a writer that no longer exists. Fail soft - a stranded
			// staging file is inert, the live record still settles on its own.
			try {
				int swept = inventoryStore.reclaimStaleStaged(ORPHAN_TMP_MAX_AGE_MILLIS);
				if (swept > 0) {
					RogueEngine.LOGGER.warn("Reclaimed {} abandoned staged inventory transaction(s)", swept);
				}
			} catch (Exception exception) {
				RogueEngine.LOGGER.warn("Could not sweep abandoned staged inventory transactions", exception);
			}
		} catch (IOException exception) {
			throw new IllegalStateException("Failed to initialize Rogue Engine journal", exception);
		}
	}

	private static void stopping(MinecraftServer server) {
		ServerRuntime runtime = RUNTIMES.get(server);
		if (runtime != null) {
			runtime.beginStop();
		}
	}
}
