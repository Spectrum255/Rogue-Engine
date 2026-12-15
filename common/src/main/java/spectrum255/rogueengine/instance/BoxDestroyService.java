package spectrum255.rogueengine.instance;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.lifecycle.RepatriationQueue;
import spectrum255.rogueengine.mixin.MinecraftServerAccessor;
import spectrum255.rogueengine.persistence.DirectoryHash;
import spectrum255.rogueengine.persistence.InstanceJournal;
import spectrum255.rogueengine.persistence.QuarantineService;
import spectrum255.rogueengine.runtime.ServerRuntime;

public final class BoxDestroyService {
	private final ServerRuntime runtime;

	public BoxDestroyService(ServerRuntime runtime) {
		this.runtime = runtime;
	}

	public PrepareResult prepare(Object owner, UUID id) {
		if (runtime.isReloading() || runtime.isStopping()) {
			return new Rejected("The engine is reloading or stopping");
		}
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null || instance.state() != BoxState.ARCHIVED) {
			return new Rejected("Only archived boxes can be destroyed: " + id);
		}
		try {
			Path source = dimensionPath(instance);
			String hash = DirectoryHash.of(source);
			String token = runtime.confirmations().prepare(owner, id, instance.stateVersion(), hash);
			return new Prepared(token, hash, source);
		} catch (Exception exception) {
			return new Rejected("Could not prepare destroy: " + exception.getMessage());
		}
	}

	public LifecycleResult confirm(Object owner, UUID id, String token) {
		if (runtime.isReloading() || runtime.isStopping()) {
			return new Rejected("The engine is reloading or stopping");
		}
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null || instance.state() != BoxState.ARCHIVED) {
			return new Rejected("Only archived boxes can be destroyed: " + id);
		}
		try {
			Path source = dimensionPath(instance);
			String hash = DirectoryHash.of(source);
			if (!runtime.confirmations().confirm(owner, id, instance.stateVersion(), hash, token)) {
				return new Rejected("Destroy confirmation is invalid, expired, or already used");
			}
			return destroy(instance, source, hash);
		} catch (Exception exception) {
			return failed(id, exception);
		}
	}

	/**
	 * Destroys without the two step handshake, for pack automation that lowered the admin command level on
	 * purpose. Everything else about a destroy is unchanged: the box must be archived, the directory is
	 * hashed, and every copy goes through the quarantine first, so the result is still recoverable.
	 */
	public LifecycleResult force(UUID id) {
		if (runtime.isReloading() || runtime.isStopping()) {
			return new Rejected("The engine is reloading or stopping");
		}
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null || instance.state() != BoxState.ARCHIVED) {
			return new Rejected("Only archived boxes can be destroyed: " + id);
		}
		try {
			Path source = dimensionPath(instance);
			return destroy(instance, source, DirectoryHash.of(source));
		} catch (Exception exception) {
			return failed(id, exception);
		}
	}

	private LifecycleResult destroy(BoxInstance instance, Path source, String hash) throws IOException {
		UUID id = instance.id();
		UUID operationId = UUID.randomUUID();
		transition(instance, BoxState.DESTROY_PENDING, operationId, "COMPLETE_DESTROY");
		BoxInstance pending = runtime.boxes().get(id).orElseThrow();
		runtime.journal().appendIntent(new InstanceJournal.WalRecord(operationId, id, BoxState.DESTROY_PENDING,
				BoxState.DESTROYED, pending.stateVersion(), pending.stateVersion() + 1, "COMPLETE_DESTROY",
				System.currentTimeMillis()));
		runtime.quarantine().quarantine(operationId, source, id, hash);
		runtime.quarantine().quarantineInventories(operationId, id, runtime.inventories().storeRoot());
		runtime.quarantine().quarantineScenes(operationId, id, runtime.sceneCache().root().resolve("scenes"));
		runtime.quarantine().quarantineRuleOverrides(operationId, id, runtime.ruleStore().root());
		BoxInstance destroyed = pending.withState(BoxState.DESTROYED, pending.stateVersion() + 1);
		runtime.journal().commit(destroyed);
		var transitioned = runtime.boxes().transition(id, BoxState.DESTROYED, pending.stateVersion());
		if (transitioned instanceof BoxManager.Rejected rejected) {
			throw new IllegalStateException(rejected.reason());
		}
		runtime.metrics().recordDestroy();
		// After the state flip, so the salvage plan can see the box is destroyed. The session records stayed in
		// the store (the quarantine only copied them), which is what lets an online player be made whole here.
		runtime.inventories().returnSessionsOfDestroyedBox(id);
		// The last chance to notice anybody: an archive that predates this booking, or one whose unload was
		// interrupted, leaves players whose saved position is inside a box that is now being deleted.
		int stranded = RepatriationQueue.bookStrandedPlayers(runtime, id);
		if (stranded > 0) {
			RogueEngine.LOGGER.warn("Destroyed box {} around {} logged out occupant(s): they will be walked back on join",
					id, stranded);
		}
		// A portal in the shared nether keeps answering to whatever the players standing there were told, so a
		// destroyed box has to be dropped from that memory too, not just from the session records.
		runtime.affiliations().forgetBox(id);
		return new Destroyed();
	}

	private LifecycleResult failed(UUID id, Exception exception) {
		if (runtime.boxes().get(id).map(BoxInstance::state).orElse(null) == BoxState.DESTROY_PENDING) {
			return new Rejected("Destroy is pending recovery: " + exception.getMessage());
		}
		markRecoveryRequired(id, exception.getMessage());
		return new Rejected("Destroy failed: " + exception.getMessage());
	}

	public void cancel(Object owner, UUID id) {
		runtime.confirmations().cancel(owner, id);
	}

	private Path dimensionPath(BoxInstance instance) throws IOException {
		Path path = ((MinecraftServerAccessor) runtime.server()).getStorageSource().getDimensionPath(instance.dimensionKey());
		var worldRoot = ((MinecraftServerAccessor) runtime.server()).getStorageSource()
				.getLevelPath(net.minecraft.world.level.storage.LevelResource.ROOT);
		spectrum255.rogueengine.persistence.AtomicFiles.verifyManagedPath(worldRoot, path);
		return path;
	}

	private void transition(BoxInstance current, BoxState target, UUID operationId, String action) throws IOException {
		long nextVersion = current.stateVersion() + 1;
		runtime.journal().appendIntent(new InstanceJournal.WalRecord(operationId, current.id(), current.state(), target,
				current.stateVersion(), nextVersion, action, System.currentTimeMillis()));
		runtime.journal().commit(current.withState(target, nextVersion));
		var result = runtime.boxes().transition(current.id(), target, current.stateVersion());
		if (result instanceof BoxManager.Rejected rejected) {
			throw new IllegalStateException(rejected.reason());
		}
	}

	private void markRecoveryRequired(UUID id, String reason) {
		RogueEngine.LOGGER.error("Box {} is entering RECOVERY_REQUIRED: {}", id, reason);
		try {
			BoxInstance current = runtime.boxes().get(id).orElseThrow();
			BoxInstance recovery = current.withState(BoxState.RECOVERY_REQUIRED, current.stateVersion() + 1);
			runtime.journal().commit(recovery);
			runtime.boxes().transition(id, BoxState.RECOVERY_REQUIRED, current.stateVersion());
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Failed to mark destroyed box {} for recovery: {}", id, reason, exception);
		}
	}

	public sealed interface PrepareResult permits Prepared, Rejected {
	}

	public record Prepared(String token, String contentHash, Path source) implements PrepareResult {
	}

	public record Rejected(String reason) implements PrepareResult, LifecycleResult {
	}

	public sealed interface LifecycleResult permits Destroyed, Rejected {
	}

	public record Destroyed() implements LifecycleResult {
	}
}
