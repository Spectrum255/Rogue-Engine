package spectrum255.rogueengine.instance;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Server-thread-only in-memory state boundary. Persistence is added by the journal layer.
 */
public final class BoxManager {
	private final Map<UUID, BoxInstance> instances = new LinkedHashMap<>();

	public BoxManager() {
	}

	public BoxManager(Iterable<BoxInstance> restored) {
		for (BoxInstance instance : restored) {
			restore(instance);
		}
	}

	public void restore(BoxInstance instance) {
		if (instances.putIfAbsent(instance.id(), instance) != null) {
			throw new IllegalArgumentException("Box UUID already exists: " + instance.id());
		}
	}

	public CreateResult create(UUID id, String name) {
		if (id == null) {
			return new Rejected("Box UUID is required");
		}
		if (instances.containsKey(id)) {
			return new Rejected("Box UUID already exists: " + id);
		}
		try {
			BoxInstance instance = BoxInstance.create(id, name);
			if (isNameTaken(instance.name())) {
				return new Rejected("Box name already exists: " + instance.name());
			}
			instances.put(id, instance);
			return new Created(instance);
		} catch (IllegalArgumentException exception) {
			return new Rejected(exception.getMessage());
		}
	}

	public static String normalizeName(String name) {
		return unwrapName(name).toLowerCase(Locale.ROOT);
	}

	/**
	 * Strips one matching pair of surrounding double quotes. Creation uses {@code greedyString}, which keeps
	 * quotes literally, while lookup used to strip them; unwrapping on both sides makes a quoted name and its
	 * bare form the same box. Only comparison and new display names are affected, never stored legacy names.
	 */
	public static String unwrapName(String name) {
		String value = name.strip();
		if (value.length() >= 2 && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"') {
			return value.substring(1, value.length() - 1).strip();
		}
		return value;
	}

	public ResolveResult resolve(String reference) {
		if (reference == null || reference.isBlank()) {
			return new NotFound(reference);
		}
		String value = reference.strip();
		try {
			UUID id = UUID.fromString(value);
			BoxInstance instance = instances.get(id);
			return instance == null ? new NotFound(value) : new Resolved(instance);
		} catch (IllegalArgumentException ignored) {
			// Not a UUID; resolve as a box name.
		}
		String normalized = normalizeName(value);
		List<BoxInstance> matches = instances.values().stream()
				.filter(instance -> instance.state() != BoxState.DESTROYED)
				.filter(instance -> normalizeName(instance.name()).equals(normalized))
				.toList();
		return switch (matches.size()) {
			case 0 -> new NotFound(value);
			case 1 -> new Resolved(matches.getFirst());
			default -> new Ambiguous(value, matches.stream().map(BoxInstance::id).toList());
		};
	}

	public String nextDefaultName() {
		String candidate = "New Box";
		int suffix = 2;
		while (isNameTaken(candidate)) {
			candidate = "New Box " + suffix++;
		}
		return candidate;
	}

	private boolean isNameTaken(String name) {
		String normalized = normalizeName(name);
		return instances.values().stream()
				.filter(instance -> instance.state() != BoxState.DESTROYED)
				.anyMatch(instance -> normalizeName(instance.name()).equals(normalized));
	}

	public TransitionResult transition(UUID id, BoxState target, long expectedVersion) {
		BoxInstance current = instances.get(id);
		if (current == null) {
			return new Rejected("Unknown box: " + id);
		}
		if (current.stateVersion() != expectedVersion) {
			return new Rejected("Box state version conflict for " + id);
		}
		if (!current.state().canTransitionTo(target)) {
			return new Rejected("Illegal box state transition: " + current.state() + " -> " + target);
		}
		BoxInstance updated = current.withState(target, expectedVersion + 1);
		instances.put(id, updated);
		return new Updated(updated);
	}

	/**
	 * Releases a name reserved by a creation that never reached the journal. The caller owns the persistence
	 * check: this boundary is in-memory only and must not learn about the journal.
	 */
	public boolean abandon(UUID id) {
		BoxInstance current = instances.get(id);
		if (current == null || current.state() != BoxState.CREATING) {
			return false;
		}
		instances.remove(id);
		return true;
	}

	public Optional<BoxInstance> get(UUID id) {
		return Optional.ofNullable(instances.get(id));
	}

	public List<BoxInstance> all() {
		return List.copyOf(instances.values());
	}

	public sealed interface CreateResult permits Created, Rejected {
	}

	public record Created(BoxInstance instance) implements CreateResult {
	}

	public sealed interface TransitionResult permits Updated, Rejected {
	}

	public record Updated(BoxInstance instance) implements TransitionResult {
	}

	public record Rejected(String reason) implements CreateResult, TransitionResult {
	}

	public sealed interface ResolveResult permits Resolved, NotFound, Ambiguous {
	}

	public record Resolved(BoxInstance instance) implements ResolveResult {
	}

	public record NotFound(String reference) implements ResolveResult {
	}

	public record Ambiguous(String name, List<UUID> candidates) implements ResolveResult {
	}
}
