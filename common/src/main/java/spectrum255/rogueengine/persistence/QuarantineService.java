package spectrum255.rogueengine.persistence;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import spectrum255.rogueengine.RogueEngine;

public final class QuarantineService {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private final Path worldRoot;
	private final Path quarantineRoot;
	private final int retentionDays;
	private final LongSupplier clock;

	public QuarantineService(Path worldRoot, int retentionDays, LongSupplier clock) {
		this.worldRoot = worldRoot.toAbsolutePath().normalize();
		this.quarantineRoot = this.worldRoot.resolve("rogueengine").resolve("quarantine");
		this.retentionDays = retentionDays;
		this.clock = clock;
	}

	public Path quarantine(Path source, UUID instanceId, String contentHash) throws IOException {
		return quarantine(UUID.randomUUID(), source, instanceId, contentHash);
	}

	public Path quarantine(UUID operationId, Path source, UUID instanceId, String contentHash) throws IOException {
		Path normalizedSource = source.toAbsolutePath().normalize();
		AtomicFiles.verifyManagedPath(worldRoot, normalizedSource);
		Path operation = quarantineRoot.resolve(operationId.toString());
		Path target = operation.resolve("dimension");
		AtomicFiles.moveDirectorySameVolume(normalizedSource, target);
		writeManifest(operation, normalizedSource, instanceId, contentHash);
		return operation;
	}

	/**
	 * Archives the inventory sessions of a destroyed box. The records are copied, not moved: a session is the
	 * player's property rather than the box's, so the live file has to stay in the store for
	 * {@code PlayerInventoryService} to hand the external half back when that player next returns. The copy
	 * keeps the destroy auditable, and an already archived file is left alone so a replay stays idempotent.
	 */
	public Path quarantineInventories(UUID operationId, UUID instanceId, Path sourceRoot) throws IOException {
		Path normalizedSource = sourceRoot.toAbsolutePath().normalize();
		AtomicFiles.verifyManagedPath(worldRoot, normalizedSource);
		Path targetRoot = quarantineRoot.resolve(operationId.toString()).resolve("inventories");
		AtomicFiles.verifyManagedPath(worldRoot, targetRoot);
		Files.createDirectories(targetRoot);
		if (Files.isDirectory(normalizedSource)) {
			try (Stream<Path> players = Files.list(normalizedSource)) {
				for (Path player : players.filter(Files::isDirectory).toList()) {
					for (String suffix : List.of(".dat", ".dat.bak")) {
						Path source = player.resolve(instanceId + suffix);
						Path target = targetRoot.resolve(player.getFileName()).resolve(instanceId + suffix);
						if (!Files.exists(source)) {
							continue;
						}
						if (Files.exists(target)) {
							continue;
						}
						Files.createDirectories(target.getParent());
						Files.copy(source, target);
					}
				}
			}
		}
		InventoryManifest manifest = new InventoryManifest(operationId.toString(), instanceId.toString(),
				worldRoot.relativize(normalizedSource).toString(), clock.getAsLong());
		AtomicFiles.writeAtomic(targetRoot.resolve("inventory-manifest.json"),
				GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
		return targetRoot;
	}

	public Path quarantineScenes(UUID operationId, UUID instanceId, Path sourceRoot) throws IOException {
		Path normalizedRoot = sourceRoot.toAbsolutePath().normalize();
		AtomicFiles.verifyManagedPath(worldRoot, normalizedRoot);
		Path targetRoot = quarantineRoot.resolve(operationId.toString()).resolve("scenes");
		Path source = normalizedRoot.resolve(instanceId.toString());
		if (!Files.exists(source)) {
			Path legacy = normalizedRoot.resolve("scenes").resolve(instanceId.toString());
			if (Files.exists(legacy)) {
				source = legacy;
			}
		}
		Path target = targetRoot.resolve(instanceId.toString());
		if (!Files.exists(source)) {
			return targetRoot;
		}
		if (Files.exists(target)) {
			throw new IOException("Both source and quarantine scene cache exist: " + instanceId);
		}
		AtomicFiles.moveDirectorySameVolume(source, target);
		SceneManifest manifest = new SceneManifest(operationId.toString(), instanceId.toString(),
				worldRoot.relativize(normalizedRoot).toString(), clock.getAsLong());
		AtomicFiles.writeAtomic(targetRoot.resolve("scene-manifest.json"),
				GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
		return targetRoot;
	}

	/**
	 * Ships the rule override file of a destroyed box into the same operation folder as its inventories and
	 * scenes, so one operation id explains every piece of state the box had.
	 */
	public Path quarantineRuleOverrides(UUID operationId, UUID instanceId, Path sourceRoot) throws IOException {
		Path normalizedSource = sourceRoot.toAbsolutePath().normalize();
		AtomicFiles.verifyManagedPath(worldRoot, normalizedSource);
		Path targetRoot = quarantineRoot.resolve(operationId.toString()).resolve("rules");
		AtomicFiles.verifyManagedPath(worldRoot, targetRoot);
		Files.createDirectories(targetRoot);
		for (String suffix : List.of(".json", ".json.bak")) {
			Path source = normalizedSource.resolve(instanceId + suffix);
			Path target = targetRoot.resolve(instanceId + suffix);
			if (!Files.exists(source)) {
				continue;
			}
			if (Files.exists(target)) {
				throw new IOException("Both source and quarantine rule override exist: " + source);
			}
			if (!Files.getFileStore(source).equals(Files.getFileStore(targetRoot))) {
				throw new IOException("Source and quarantine rule override are on different volumes");
			}
			Files.move(source, target);
		}
		RuleManifest manifest = new RuleManifest(operationId.toString(), instanceId.toString(),
				worldRoot.relativize(normalizedSource).toString(), clock.getAsLong());
		AtomicFiles.writeAtomic(targetRoot.resolve("rule-manifest.json"),
				GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
		return targetRoot;
	}

	public Path recover(UUID operationId, UUID instanceId, Path source) throws IOException {
		Path normalizedSource = source.toAbsolutePath().normalize();
		AtomicFiles.verifyManagedPath(worldRoot, normalizedSource);
		Path operation = quarantineRoot.resolve(operationId.toString());
		Path target = operation.resolve("dimension");
		Path manifestPath = operation.resolve("manifest.json");
		boolean sourceExists = Files.exists(source);
		boolean targetExists = Files.exists(target);
		if (sourceExists && targetExists) {
			throw new IOException("Both source and quarantine dimension exist: " + operationId);
		}
		if (!sourceExists && !targetExists) {
			throw new IOException("Neither source nor quarantine dimension exists: " + operationId);
		}
		if (Files.exists(manifestPath)) {
			if (!targetExists || !isQuarantined(operationId, instanceId)) {
				throw new IOException("Quarantine manifest does not match operation: " + operationId);
			}
			verifyContents(operation, manifestPath, target);
			return operation;
		}
		String contentHash;
		if (targetExists) {
			contentHash = DirectoryHash.of(target);
		} else {
			contentHash = DirectoryHash.of(normalizedSource);
			AtomicFiles.moveDirectorySameVolume(normalizedSource, target);
		}
		writeManifest(operation, normalizedSource, instanceId, contentHash);
		return operation;
	}

	/**
	 * The one place a recorded hash meets the bytes it describes. A mismatch is reported rather than thrown: the
	 * destroy this folder documents already happened, and refusing to finish the recovery over a damaged backup
	 * would strand the box in a state with no exit. What the operator has to learn, before reaching for the copy
	 * as salvage, is that it is not what the manifest says it is.
	 */
	private static void verifyContents(Path operation, Path manifestPath, Path target) {
		Manifest manifest = readManifest(manifestPath);
		if (manifest == null || manifest.contentHash() == null || manifest.contentHash().isBlank()) {
			return;
		}
		try {
			String actual = DirectoryHash.of(target);
			if (!actual.equals(manifest.contentHash())) {
				RogueEngine.LOGGER.error("Quarantine {} holds {} but its manifest recorded {}; the copy is not what "
						+ "the destroy wrote", operation.getFileName(), actual, manifest.contentHash());
			}
		} catch (IOException failure) {
			RogueEngine.LOGGER.warn("Could not re-hash the quarantine copy {}", operation.getFileName(), failure);
		}
	}

	private void writeManifest(Path operation, Path source, UUID instanceId, String contentHash) throws IOException {
		Manifest manifest = new Manifest(operation.getFileName().toString(), instanceId.toString(), contentHash,
				worldRoot.relativize(source).toString(), clock.getAsLong());
		AtomicFiles.writeAtomic(operation.resolve("manifest.json"), GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
	}

	public boolean isQuarantined(UUID operationId, UUID instanceId) throws IOException {
		Path operation = quarantineRoot.resolve(operationId.toString());
		if (!Files.isRegularFile(operation.resolve("manifest.json")) || !Files.isDirectory(operation.resolve("dimension"))) {
			return false;
		}
		Manifest manifest = GSON.fromJson(Files.readString(operation.resolve("manifest.json"), StandardCharsets.UTF_8), Manifest.class);
		return manifest != null && instanceId.toString().equals(manifest.instanceId());
	}

	public void purgeExpired() throws IOException {
		if (!Files.isDirectory(quarantineRoot)) {
			return;
		}
		long cutoff = clock.getAsLong() - retentionDays * 86_400_000L;
		try (Stream<Path> operations = Files.list(quarantineRoot)) {
			for (Path operation : operations.filter(Files::isDirectory).toList()) {
				Path manifestPath = operation.resolve("manifest.json");
				if (!Files.isRegularFile(manifestPath)) {
					continue;
				}
				Manifest manifest = readManifest(manifestPath);
				if (!describesContents(operation, manifest)) {
					// Retention may expire, identity may not. A manifest that cannot say whose data this was and
					// what it hashed to is exactly the case where deleting is unrecoverable and keeping it costs
					// a folder, so the sweep leaves it and only speaks up once the files are past retention too.
					if (Files.getLastModifiedTime(operation).toMillis() < cutoff) {
						RogueEngine.LOGGER.warn("Keeping the quarantine folder {}: its manifest is unreadable or "
								+ "incomplete, and its contents cannot be traced back to a box", operation.getFileName());
					}
					continue;
				}
				if (manifest.createdAtMillis() >= cutoff) {
					continue;
				}
				AtomicFiles.verifyManagedPath(worldRoot, operation);
				try (Stream<Path> paths = Files.walk(operation)) {
					for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
						Files.delete(path);
					}
				}
			}
		}
	}

	/** An empty or truncated file deserialises into a field-less record rather than failing, so it is read here. */
	private static Manifest readManifest(Path manifestPath) {
		try {
			return GSON.fromJson(Files.readString(manifestPath, StandardCharsets.UTF_8), Manifest.class);
		} catch (IOException | com.google.gson.JsonSyntaxException failure) {
			RogueEngine.LOGGER.warn("Could not read the quarantine manifest {}", manifestPath, failure);
			return null;
		}
	}

	/** Whether this manifest is the kind of record a deletion can be trusted to. */
	private static boolean describesContents(Path operation, Manifest manifest) {
		if (manifest == null || manifest.contentHash() == null || manifest.contentHash().isBlank()
				|| manifest.createdAtMillis() <= 0L) {
			return false;
		}
		if (!operation.getFileName().toString().equals(manifest.operationId())) {
			return false;
		}
		try {
			UUID.fromString(manifest.instanceId());
			return true;
		} catch (IllegalArgumentException exception) {
			return false;
		}
	}

	private record Manifest(String operationId, String instanceId, String contentHash, String originalPath, long createdAtMillis) {
	}

	private record InventoryManifest(String operationId, String instanceId, String originalPath, long createdAtMillis) {
	}

	private record SceneManifest(String operationId, String instanceId, String originalPath, long createdAtMillis) {
	}

	private record RuleManifest(String operationId, String instanceId, String originalPath, long createdAtMillis) {
	}
}
