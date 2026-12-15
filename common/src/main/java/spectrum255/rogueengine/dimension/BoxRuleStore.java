package spectrum255.rogueengine.dimension;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.persistence.AtomicFiles;

/**
 * The per-box override file under {@code <world>/data/rogueengine/rules}. Sits next to {@code inventories} and
 * {@code respawns} on purpose: it is gameplay state of one save, so it travels with the save and disappears
 * when the save does.
 */
public final class BoxRuleStore {
	private final Path root;

	public BoxRuleStore(Path root) {
		this.root = root.toAbsolutePath().normalize();
	}

	public Path root() {
		return root;
	}

	/** Same shape as {@code PlayerInventoryStore.path(UUID, UUID)}: guard first, then answer the path. */
	public Path path(UUID instanceId) {
		Path candidate = root.resolve(instanceId + ".json");
		try {
			AtomicFiles.verifyManagedPath(root, candidate);
		} catch (IOException exception) {
			throw new IllegalArgumentException("Invalid rule override path", exception);
		}
		return candidate;
	}

	public Path bakPath(UUID instanceId) {
		Path target = path(instanceId);
		return target.resolveSibling(target.getFileName() + ".bak");
	}

	/** Missing or unreadable answers {@link BoxRuleOverrides#EMPTY}; a broken file is kept as {@code .bak}. */
	public BoxRuleOverrides read(UUID instanceId) {
		Path target = path(instanceId);
		try {
			byte[] raw = AtomicFiles.readIfPresent(target);
			if (raw == null) {
				return BoxRuleOverrides.EMPTY;
			}
			JsonElement json = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8));
			var decoded = BoxRuleOverrides.CODEC.parse(JsonOps.INSTANCE, json);
			if (decoded.result().isPresent()) {
				return decoded.result().orElseThrow();
			}
			RogueEngine.LOGGER.warn("Ignoring corrupt rule override {}: {}", target,
					decoded.error().orElseThrow().message());
			moveAside(instanceId);
			return BoxRuleOverrides.EMPTY;
		} catch (IOException | RuntimeException failure) {
			RogueEngine.LOGGER.warn("Ignoring unreadable rule override {}", target, failure);
			try {
				moveAside(instanceId);
			} catch (IOException quarantined) {
				RogueEngine.LOGGER.warn("Could not quarantine {}", target, quarantined);
			}
			return BoxRuleOverrides.EMPTY;
		}
	}

	/** Atomic write. An empty diff deletes the file instead of leaving a stub. */
	public void write(UUID instanceId, BoxRuleOverrides overrides) throws IOException {
		Path target = path(instanceId);
		if (overrides.isEmpty()) {
			delete(instanceId);
			return;
		}
		if (read(instanceId).equals(overrides)) {
			return;	// a no-op edit must not dirty the file (and its mtime) on every command
		}
		Files.createDirectories(root);
		JsonElement json = BoxRuleOverrides.CODEC.encodeStart(JsonOps.INSTANCE, overrides)
				.resultOrPartial(message -> RogueEngine.LOGGER.error("Cannot serialise rule overrides: {}", message))
				.orElseThrow();
		// The house JSON writer, copied from CommandPermissionsStore so every config-ish file looks the same.
		String text = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(json);
		AtomicFiles.writeAtomic(target, text.getBytes(StandardCharsets.UTF_8));
	}

	public void delete(UUID instanceId) throws IOException {
		AtomicFiles.deleteWithRetry(path(instanceId));
	}

	private void moveAside(UUID instanceId) throws IOException {
		Path target = path(instanceId);
		if (Files.isRegularFile(target)) {
			Files.move(target, bakPath(instanceId));
		}
	}
}
