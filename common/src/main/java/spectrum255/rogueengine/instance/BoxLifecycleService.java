package spectrum255.rogueengine.instance;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import net.minecraft.server.level.ServerLevel;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.dimension.BoxAvailability;
import spectrum255.rogueengine.lifecycle.RepatriationQueue;
import spectrum255.rogueengine.persistence.InstanceJournal;
import spectrum255.rogueengine.runtime.ServerRuntime;

public final class BoxLifecycleService {
	private final ServerRuntime runtime;

	public BoxLifecycleService(ServerRuntime runtime) {
		this.runtime = runtime;
	}

	public LifecycleResult archive(UUID id) {
		if (runtime.isReloading() || runtime.isStopping()) {
			return new Rejected("The engine is reloading or stopping");
		}
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		// A box parked in RECOVERY_REQUIRED is archived on purpose: it is how an operator retires a scene that
		// failed to reset or restore without losing the files that explain the failure.
		if (instance == null || (instance.state() != BoxState.ACTIVE
				&& instance.state() != BoxState.RECOVERY_REQUIRED)) {
			return new Rejected("Box is not active or awaiting recovery: " + id);
		}
		// The whole family, not just the body: isolating the dimensions around a box means a player standing in its
		// nether is inside the box for every purpose this method cares about, and archiving around them would strand
		// both the player and their inventory session.
		List<ServerLevel> family = runtime.dimensions().loadedFamily(id);
		// A box whose dimension stayed out has nothing to unload and nobody inside, so it only needs the state flip.
		// A RECOVERY_REQUIRED box is exactly that case after a reset that unloaded the family and then failed: the
		// state machine already allows it to archive, so requiring a loaded dimension here would strand it forever.
		if (family.isEmpty() && !BoxAvailability.isUnavailable(id) && instance.state() != BoxState.RECOVERY_REQUIRED) {
			return new Rejected("Box dimension is not loaded: " + id);
		}
		if (!family.isEmpty()) {
			if (family.stream().anyMatch(level -> !level.players().isEmpty())) {
				return new Rejected("Box still has online players");
			}
			if (runtime.preparation().hasPending(family)) {
				return new Rejected("A teleport is still being prepared");
			}
		}
		try {
			transitionJournalAndMemory(instance, BoxState.ARCHIVING, "COMPLETE_ARCHIVE");
			if (!family.isEmpty()) {
				runtime.dimensions().unloadFamily(id);
				bookLoggedOutOccupants(id);
			}
			BoxInstance archiving = runtime.boxes().get(id).orElseThrow();
			transitionJournalAndMemory(archiving, BoxState.ARCHIVED, "COMPLETE_ARCHIVE");
			runtime.metrics().recordArchive();
			return new Success();
		} catch (Exception exception) {
			markRecoveryRequired(id, exception.getMessage());
			return new Rejected("Archive failed: " + exception.getMessage());
		}
	}

	public LifecycleResult restore(UUID id) {
		if (runtime.isReloading() || runtime.isStopping()) {
			return new Rejected("The engine is reloading or stopping");
		}
		BoxInstance instance = runtime.boxes().get(id).orElse(null);
		if (instance == null || instance.state() != BoxState.ARCHIVED) {
			return new Rejected("Box is not archived: " + id);
		}
		var definition = runtime.journal().definition(id).orElse(null);
		if (definition == null) {
			return new Rejected("Box definition is missing: " + id);
		}
		// Refused before anything is written: an unavailable box is waiting for its data, not broken, so it must
		// never be pushed into the terminal recovery state.
		if (BoxAvailability.isUnavailable(id)) {
			return new Rejected("Box profile data is missing: " + id);
		}
		try {
			transitionJournalAndMemory(instance, BoxState.RESTORING, "COMPLETE_RESTORE");
			runtime.dimensions().load(definition);
			BoxInstance restoring = runtime.boxes().get(id).orElseThrow();
			transitionJournalAndMemory(restoring, BoxState.ACTIVE, "COMPLETE_RESTORE");
			runtime.metrics().recordRestore();
			return new Success();
		} catch (Exception exception) {
			markRecoveryRequired(id, exception.getMessage());
			return new Rejected("Restore failed: " + exception.getMessage());
		}
	}

	/**
	 * Hands the players who logged out inside the box to the repatriation queue. The online occupancy check above
	 * cannot see them, and once the family is unloaded vanilla drops them at the coordinates they had inside the box
	 * - in whichever dimension they land - so the next join has to walk them back out.
	 */
	private void bookLoggedOutOccupants(UUID id) {
		int stranded = RepatriationQueue.bookStrandedPlayers(runtime, id);
		if (stranded > 0) {
			RogueEngine.LOGGER.warn("Archived box {} around {} logged out occupant(s): they will be walked back on join",
					id, stranded);
		}
	}

	private void transitionJournalAndMemory(BoxInstance current, BoxState target, String action) throws IOException {
		long nextVersion = current.stateVersion() + 1;
		runtime.journal().appendIntent(new InstanceJournal.WalRecord(UUID.randomUUID(), current.id(), current.state(), target,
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
			var result = runtime.boxes().transition(id, BoxState.RECOVERY_REQUIRED, current.stateVersion());
			if (result instanceof BoxManager.Rejected rejected) {
				RogueEngine.LOGGER.warn("Recovery state mismatch for {}: {}", id, rejected.reason());
			}
		} catch (Exception exception) {
			RogueEngine.LOGGER.error("Failed to mark box {} for recovery: {}", id, reason, exception);
		}
	}

	public sealed interface LifecycleResult permits Success, Rejected {
	}

	public record Success() implements LifecycleResult {
	}

	public record Rejected(String reason) implements LifecycleResult {
	}
}
