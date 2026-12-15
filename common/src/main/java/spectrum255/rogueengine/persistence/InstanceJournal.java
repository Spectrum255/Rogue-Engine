package spectrum255.rogueengine.persistence;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import com.mojang.serialization.JsonOps;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.map.SceneSelectionSnapshot;
import spectrum255.rogueengine.map.SceneSelectionSnapshotCodec;
import spectrum255.rogueengine.instance.BoxDefinition;
import spectrum255.rogueengine.instance.BoxInstance;
import spectrum255.rogueengine.instance.BoxManager;
import spectrum255.rogueengine.instance.BoxState;

public final class InstanceJournal {
	// Boxes are prepared on background threads while commands run on the server thread, so every reader
	// and writer of the catalog is serialized on this instance: writeCatalog is a read-modify-write and
	// instances/definitions are plain LinkedHashMaps.
	private static final int SCHEMA_VERSION = 1;
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static final Gson COMPACT_GSON = new GsonBuilder().disableHtmlEscaping().create();

	private final Path dataDirectory;
	private final Path catalogFile;
	private final Path backupFile;
	private final Path walFile;
	private final Map<UUID, BoxInstance> instances = new LinkedHashMap<>();
	private final Map<UUID, BoxDefinition> definitions = new LinkedHashMap<>();
	private final LoadResult initialSnapshot;

	public InstanceJournal(Path dataDirectory) throws IOException {
		this.dataDirectory = dataDirectory.toAbsolutePath().normalize();
		this.catalogFile = this.dataDirectory.resolve("catalog-v1.json");
		this.backupFile = this.dataDirectory.resolve("catalog-v1.json.bak");
		this.walFile = this.dataDirectory.resolve("operations-v1.wal");
		this.initialSnapshot = readSnapshot(false);
		this.instances.putAll(initialSnapshot.instances());
		this.definitions.putAll(initialSnapshot.definitions());
	}

	/** The snapshot the constructor already read, so startup does not parse the catalog twice. */
	public LoadResult initialSnapshot() {
		return initialSnapshot;
	}

	public synchronized void begin(BoxInstance instance) throws IOException {
		begin(instance, null);
	}

	public synchronized void begin(BoxInstance instance, BoxDefinition definition) throws IOException {
		if (definition != null && !definition.instanceId().equals(instance.id())) {
			throw new IOException("Definition UUID does not match box UUID");
		}
		if (instance.state() != BoxState.CREATING || instance.stateVersion() != 1) {
			throw new IOException("A new box must start in CREATING at version 1");
		}
		if (instances.containsKey(instance.id())) {
			throw new IOException("Box already exists: " + instance.id());
		}
		String normalizedName = BoxManager.normalizeName(instance.name());
		for (BoxInstance existing : instances.values()) {
			if (existing.state() != BoxState.DESTROYED
					&& BoxManager.normalizeName(existing.name()).equals(normalizedName)) {
				throw new IOException("Box name already exists: " + instance.name());
			}
		}
		Map<UUID, BoxInstance> candidate = new LinkedHashMap<>(instances);
		Map<UUID, BoxDefinition> candidateDefinitions = new LinkedHashMap<>(definitions);
		candidate.put(instance.id(), instance);
		if (definition != null) {
			candidateDefinitions.put(instance.id(), definition);
		}
		writeCatalog(candidate, candidateDefinitions);
		instances.put(instance.id(), instance);
		if (definition != null) {
			definitions.put(instance.id(), definition);
		}
		checkpointWal();
	}

	public synchronized void appendIntent(WalRecord record) throws IOException {
		validateIntent(record);
		Files.createDirectories(dataDirectory);
		byte[] line = (COMPACT_GSON.toJson(record) + "\n").getBytes(StandardCharsets.UTF_8);
		try (FileChannel channel = FileChannel.open(walFile, StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)) {
			ByteBuffer buffer = ByteBuffer.wrap(line);
			while (buffer.hasRemaining()) {
				channel.write(buffer);
			}
			channel.force(true);
		}
	}

	public synchronized void commit(BoxInstance updated) throws IOException {
		BoxInstance current = instances.get(updated.id());
		if (current == null) {
			throw new IOException("Cannot commit unknown box: " + updated.id());
		}
		if (updated.stateVersion() <= current.stateVersion() || !current.state().canTransitionTo(updated.state())) {
			throw new IOException("Illegal catalog transition for " + updated.id() + ": " + current.state() + " -> " + updated.state());
		}
		Map<UUID, BoxInstance> candidate = new LinkedHashMap<>(instances);
		candidate.put(updated.id(), updated);
		Map<UUID, BoxDefinition> candidateDefinitions = definitions;
		if (updated.state() == BoxState.DESTROYED && definitions.containsKey(updated.id())) {
			// The last thing a destroyed box still costs. Its frozen profile can never be read again - the box
			// cannot be entered, restored or reset - while the row above still answers the name release, `info`
			// and every "this box was destroyed" report. Without this the catalog grows for the life of the world
			// and each later transition rewrites the whole of it.
			candidateDefinitions = new LinkedHashMap<>(definitions);
			candidateDefinitions.remove(updated.id());
		}
		writeCatalog(candidate, candidateDefinitions);
		instances.put(updated.id(), updated);
		if (candidateDefinitions != definitions) {
			definitions.remove(updated.id());
		}
		// The transition this commit represents is now in the catalog, so its intent line is spent.
		checkpointWal();
	}

	public synchronized void updateDefinition(BoxDefinition updated) throws IOException {
		if (!instances.containsKey(updated.instanceId())) {
			throw new IOException("Cannot update definition for unknown box: " + updated.instanceId());
		}
		Map<UUID, BoxDefinition> candidate = new LinkedHashMap<>(definitions);
		candidate.put(updated.instanceId(), updated);
		writeCatalog(instances, candidate);
		definitions.put(updated.instanceId(), updated);
	}

	public synchronized LoadResult load() throws IOException {
		return readSnapshot(false);
	}

	/** Reads the journal and truncates a half-written WAL tail; only the recovery path may do that. */
	public synchronized LoadResult loadForRecovery() throws IOException {
		return readSnapshot(true);
	}

	private LoadResult readSnapshot(boolean truncateWal) throws IOException {
		JsonObject document = readCatalogDocument();
		Map<UUID, BoxInstance> loadedInstances = readCatalog(document);
		List<WalRecord> pending = new ArrayList<>();
		if (Files.exists(walFile)) {
			if (truncateWal) {
				truncateIncompleteWalTail();
			}
			List<String> lines = readWalLines();
			for (int index = 0; index < lines.size(); index++) {
				String line = lines.get(index);
				if (line.isBlank()) {
					continue;
				}
				WalRecord record = parseWalRecord(line, index + 1);
				BoxInstance current = loadedInstances.get(record.instanceId());
				if (current != null && current.stateVersion() >= record.targetVersion()) {
					continue;
				}
				validateIntent(record, loadedInstances);
				pending.add(record);
			}
		}
		return new LoadResult(Collections.unmodifiableMap(loadedInstances), List.copyOf(pending),
				readDefinitions(document, loadedInstances));
	}

	private void truncateIncompleteWalTail() throws IOException {
		byte[] bytes = Files.readAllBytes(walFile);
		if (bytes.length == 0 || bytes[bytes.length - 1] == '\n') {
			return;
		}
		int completeEnd = bytes.length - 1;
		while (completeEnd >= 0 && bytes[completeEnd] != '\n') {
			completeEnd--;
		}
		completeEnd++;
		try (FileChannel channel = FileChannel.open(walFile, StandardOpenOption.WRITE)) {
			channel.truncate(completeEnd);
			channel.force(true);
		}
	}

	private JsonObject readCatalogDocument() throws IOException {
		byte[] content = AtomicFiles.readIfPresent(catalogFile);
		if (content == null) {
			return null;
		}
		try {
			return parseCatalogDocument(content);
		} catch (IOException corrupt) {
			// writeCatalog keeps the previous document in a side file for exactly this failure, and refusing to
			// start is not recovery. An absent primary is an empty journal rather than a lost one, so only a
			// present-but-unreadable catalog falls back.
			byte[] backup = AtomicFiles.readIfPresent(backupFile);
			if (backup == null) {
				throw corrupt;
			}
			try {
				JsonObject document = parseCatalogDocument(backup);
				RogueEngine.LOGGER.warn("Box catalog is unreadable ({}); starting from the previous catalog in {}",
						corrupt.getMessage(), backupFile.getFileName());
				return document;
			} catch (IOException backupFailure) {
				backupFailure.addSuppressed(corrupt);
				throw backupFailure;
			}
		}
	}

	private JsonObject parseCatalogDocument(byte[] content) throws IOException {
		JsonElement json;
		try {
			json = JsonParser.parseString(new String(content, StandardCharsets.UTF_8));
		} catch (JsonSyntaxException exception) {
			throw new IOException("Corrupt box catalog", exception);
		}
		if (!json.isJsonObject()) {
			throw new IOException("Box catalog is not a JSON object");
		}
		JsonObject root = json.getAsJsonObject();
		JsonElement schema = root.get("schema_version");
		if (schema == null || !schema.isJsonPrimitive() || !schema.getAsJsonPrimitive().isNumber()
				|| schema.getAsInt() != SCHEMA_VERSION) {
			throw new IOException("Unsupported box catalog schema");
		}
		JsonElement catalogInstances = root.get("instances");
		if (catalogInstances == null || !catalogInstances.isJsonArray()) {
			throw new IOException("Box catalog has no instances array");
		}
		return root;
	}

	private List<String> readWalLines() throws IOException {
		byte[] bytes = Files.readAllBytes(walFile);
		List<String> lines = new String(bytes, StandardCharsets.UTF_8).lines().toList();
		if (bytes.length > 0 && bytes[bytes.length - 1] != '\n' && !lines.isEmpty()) {
			// A crash left the last record half written. Reading must tolerate it so the server can still
			// start; only loadForRecovery() is allowed to truncate the file.
			return lines.subList(0, lines.size() - 1);
		}
		return lines;
	}

	private Map<UUID, BoxInstance> readCatalog(JsonObject document) throws IOException {
		Map<UUID, BoxInstance> result = new LinkedHashMap<>();
		if (document == null) {
			return result;
		}
		for (JsonElement element : document.getAsJsonArray("instances")) {
			if (!element.isJsonObject()) {
				throw new IOException("Box catalog entry is not a JSON object");
			}
			CatalogEntry entry;
			try {
				entry = GSON.fromJson(element, CatalogEntry.class);
			} catch (JsonSyntaxException exception) {
				throw new IOException("Corrupt box catalog entry", exception);
			}
			if (entry == null || entry.uuid() == null || entry.name() == null || entry.dimension_key() == null
					|| entry.state() == null) {
				throw new IOException("Incomplete box catalog entry");
			}
			UUID id;
			Identifier dimensionIdentifier;
			BoxState state;
			try {
				id = UUID.fromString(entry.uuid());
				dimensionIdentifier = Identifier.parse(entry.dimension_key());
				state = BoxState.valueOf(entry.state());
			} catch (RuntimeException exception) {
				throw new IOException("Malformed box catalog entry: " + entry.uuid(), exception);
			}
			ResourceKey<Level> dimensionKey = ResourceKey.create(Registries.DIMENSION, dimensionIdentifier);
			if (!BoxInstance.dimensionKey(id).equals(dimensionKey)) {
				throw new IOException("Box dimension key does not match its UUID: " + id);
			}
			BoxInstance instance = new BoxInstance(id, entry.name(), dimensionKey, state, entry.state_version());
			if (result.putIfAbsent(id, instance) != null) {
				throw new IOException("Duplicate box in catalog: " + id);
			}
		}
		return result;
	}

	private WalRecord parseWalRecord(String line, int lineNumber) throws IOException {
		try {
			WalRecord record = GSON.fromJson(line, WalRecord.class);
			if (record == null || record.operationId() == null || record.instanceId() == null
					|| record.fromState() == null || record.toState() == null || record.recoveryAction() == null) {
				throw new IOException("Incomplete WAL record at line " + lineNumber);
			}
			return record;
		} catch (JsonSyntaxException | IllegalArgumentException exception) {
			throw new IOException("Corrupt WAL record at line " + lineNumber, exception);
		}
	}

	private void validateIntent(WalRecord record) throws IOException {
		validateIntent(record, instances);
	}

	private void validateIntent(WalRecord record, Map<UUID, BoxInstance> source) throws IOException {
		if (record.targetVersion() != record.expectedVersion() + 1) {
			throw new IOException("WAL target version must be expectedVersion + 1");
		}
		if (!record.fromState().canTransitionTo(record.toState())) {
			throw new IOException("Illegal WAL transition: " + record.fromState() + " -> " + record.toState());
		}
		BoxInstance current = source.get(record.instanceId());
		if (current == null) {
			throw new IOException("WAL record has no box in the catalog: " + record.instanceId());
		}
		if (current.state() != record.fromState() || current.stateVersion() != record.expectedVersion()) {
			throw new IOException("WAL record does not match the catalog: box " + record.instanceId() + " is "
					+ current.state() + " at v" + current.stateVersion() + ", the intent expects "
					+ record.fromState() + " at v" + record.expectedVersion());
		}
	}

	private void writeCatalog(Map<UUID, BoxInstance> snapshot, Map<UUID, BoxDefinition> definitionSnapshot) throws IOException {
		Files.createDirectories(dataDirectory);
		byte[] previous = AtomicFiles.readIfPresent(catalogFile);
		// Only promote a primary we can actually parse into the backup. When the journal started from the backup
		// after a corruption, the on-disk primary still holds those bad bytes; copying them over the backup would
		// destroy the last recoverable snapshot, so a failed write would then leave both files unusable.
		if (previous != null && isReadableCatalog(previous)) {
			AtomicFiles.writeAtomic(backupFile, previous);
		}
		Catalog catalog = new Catalog(SCHEMA_VERSION, snapshot.values().stream()
				.map(instance -> CatalogEntry.from(instance, definitionSnapshot.get(instance.id())))
				.toList());
		AtomicFiles.writeAtomic(catalogFile, GSON.toJson(catalog).getBytes(StandardCharsets.UTF_8));
	}

	/** Whether a byte array parses as a catalog document, so the backup is never fed garbage. */
	private boolean isReadableCatalog(byte[] content) {
		try {
			parseCatalogDocument(content);
			return true;
		} catch (IOException | RuntimeException exception) {
			return false;
		}
	}

	/**
	 * Rewrites the log so it holds only the operations the catalog has not absorbed. Every transition appends a
	 * line, and {@link #readSnapshot} already skips a record whose box reached the target version, so a resolved
	 * line says nothing that the catalog does not - it only makes each later load read a longer file, and a server
	 * that has run for months pays that on every boot and every recovery query.
	 *
	 * <p>A failure here does not undo the commit that earned it: the catalog is already on disk and the worst case
	 * is a log that stays as long as it was, so it is logged rather than thrown.</p>
	 */
	private void checkpointWal() {
		try {
			if (!Files.exists(walFile)) {
				return;
			}
			StringBuilder kept = new StringBuilder();
			for (String line : readWalLines()) {
				if (line.isBlank() || isAbsorbed(line)) {
					continue;
				}
				kept.append(line).append('\n');
			}
			byte[] content = kept.toString().getBytes(StandardCharsets.UTF_8);
			if (Arrays.equals(Files.readAllBytes(walFile), content)) {
				return;
			}
			AtomicFiles.writeAtomic(walFile, content);
		} catch (IOException | RuntimeException exception) {
			RogueEngine.LOGGER.warn("Could not checkpoint the instance journal log", exception);
		}
	}

	/**
	 * True only for a well formed record this catalog has already reached. Anything unreadable stays: the log
	 * refusing to parse is the failure the operator has to be told about, and a housekeeping pass must not quietly
	 * delete the evidence of it.
	 */
	private boolean isAbsorbed(String line) {
		try {
			WalRecord record = parseWalRecord(line, 0);
			BoxInstance current = instances.get(record.instanceId());
			return current != null && current.stateVersion() >= record.targetVersion();
		} catch (IOException | RuntimeException exception) {
			return false;
		}
	}

	public record WalRecord(
			UUID operationId,
			UUID instanceId,
			BoxState fromState,
			BoxState toState,
			long expectedVersion,
			long targetVersion,
			String recoveryAction,
			long timestampMillis) {
	}

	public synchronized Optional<BoxDefinition> definition(UUID id) {
		return Optional.ofNullable(definitions.get(id));
	}

	public record LoadResult(Map<UUID, BoxInstance> instances, List<WalRecord> pendingOperations,
			Map<UUID, BoxDefinition> definitions) {
	}

	private record Catalog(int schema_version, List<CatalogEntry> instances) {
	}

	private record CatalogEntry(String uuid, String name, String dimension_key, String state, long state_version,
			DefinitionEntry definition) {
		private static CatalogEntry from(BoxInstance instance, BoxDefinition definition) {
			return new CatalogEntry(
					instance.id().toString(),
					instance.name(),
					instance.dimensionKey().identifier().toString(),
					instance.state().name(),
					instance.stateVersion(),
					definition == null ? null : DefinitionEntry.from(definition));
		}
	}

	private record DefinitionEntry(String instance_id, String profile_id, String profile_json, String profile_hash,
			String dependency_hash, String level_stem_json, long seed, JsonElement scene_snapshot) {
		private static DefinitionEntry from(BoxDefinition definition) {
			JsonElement sceneSnapshot = definition.sceneSnapshot() == null ? null
					: SceneSelectionSnapshotCodec.CODEC.encodeStart(JsonOps.INSTANCE, definition.sceneSnapshot())
							.result().orElseThrow();
			return new DefinitionEntry(definition.instanceId().toString(), definition.profileId().toString(),
					definition.profileJson(), definition.profileHash(), definition.dependencyHash(),
					definition.levelStemJson(), definition.seed(), sceneSnapshot);
		}
	}

	private Map<UUID, BoxDefinition> readDefinitions(JsonObject document, Map<UUID, BoxInstance> instances) throws IOException {
		Map<UUID, BoxDefinition> result = new LinkedHashMap<>();
		if (document == null) {
			return Collections.unmodifiableMap(result);
		}
		for (JsonElement element : document.getAsJsonArray("instances")) {
			CatalogEntry entry = GSON.fromJson(element, CatalogEntry.class);
			if (entry == null || entry.definition() == null) {
				continue;
			}
			DefinitionEntry definition = entry.definition();
			UUID id;
			Identifier profileId;
			SceneSelectionSnapshot sceneSnapshot;
			try {
				id = UUID.fromString(definition.instance_id());
				profileId = Identifier.parse(definition.profile_id());
				sceneSnapshot = definition.scene_snapshot() == null ? null
						: SceneSelectionSnapshotCodec.CODEC.parse(JsonOps.INSTANCE, definition.scene_snapshot()).getOrThrow();
			} catch (RuntimeException exception) {
				throw new IOException("Malformed box definition: " + definition.instance_id(), exception);
			}
			if (!instances.containsKey(id)) {
				throw new IOException("Definition references unknown box: " + id);
			}
			result.put(id, new BoxDefinition(id, profileId, definition.profile_json(), definition.profile_hash(),
					definition.dependency_hash(), definition.level_stem_json(), definition.seed(), sceneSnapshot));
		}
		return Collections.unmodifiableMap(result);
	}
}
