package spectrum255.rogueengine.dimension;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The boxes whose dimension could not be brought back, with the reason why. Deliberately the same shape and the same
 * lifecycle as {@link DimensionSeeds} and {@link BoxRuleViews}: a static table that only
 * {@code ServerLifecycleHooks} writes and the whole server drops when it stops. A box in here is not broken, it is
 * merely waiting for the data it was frozen with, so nothing may push it into a terminal state.
 */
public final class BoxAvailability {
	private static final Map<UUID, BoxRestoreOutcome.Skipped> UNAVAILABLE = new ConcurrentHashMap<>();

	private BoxAvailability() {
	}

	public static void mark(BoxRestoreOutcome.Skipped skip) {
		UNAVAILABLE.put(Objects.requireNonNull(skip, "skip").instanceId(), skip);
	}

	public static void clear(UUID instanceId) {
		UNAVAILABLE.remove(instanceId);
	}

	public static boolean isUnavailable(UUID instanceId) {
		return UNAVAILABLE.containsKey(instanceId);
	}

	public static Optional<BoxRestoreOutcome.Skipped> info(UUID instanceId) {
		return Optional.ofNullable(UNAVAILABLE.get(instanceId));
	}

	public static Collection<BoxRestoreOutcome.Skipped> all() {
		return List.copyOf(UNAVAILABLE.values());
	}

	public static void clearAll() {
		UNAVAILABLE.clear();
	}
}
