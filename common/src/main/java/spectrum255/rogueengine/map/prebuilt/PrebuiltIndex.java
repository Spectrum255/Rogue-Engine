package spectrum255.rogueengine.map.prebuilt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockPos;
import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.persistence.AtomicFiles;

/**
 * Instance level record of which sources were already prebuilt. Its only job is to keep a restart or a
 * repeated world entry from walking (and hashing) the same 90 MB source layer again: a {@code READY}
 * entry short circuits the scan, while the manifest on disk stays the authoritative state.
 */
public record PrebuiltIndex(int schemaVersion, List<Entry> entries) {
	public static final String FILE_NAME = "index.json";
	public static final int CURRENT_SCHEMA_VERSION = 1;
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	private static final Codec<Entry> ENTRY_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.STRING.fieldOf("source_id").forGetter(Entry::sourceId),
			Codec.STRING.fieldOf("source_hash").forGetter(Entry::sourceHash),
			BlockPos.CODEC.fieldOf("anchor").forGetter(Entry::anchor),
			Codec.STRING.fieldOf("cache_key").forGetter(Entry::cacheKey),
			PrebuiltStatus.CODEC.fieldOf("status").forGetter(Entry::status),
			Codec.intRange(0, Integer.MAX_VALUE).fieldOf("chunk_total").forGetter(Entry::chunkTotal),
			Codec.STRING.xmap(Optional::of, Optional::get).optionalFieldOf("error", Optional.empty())
					.forGetter(Entry::error),
			Codec.LONG.fieldOf("updated_at").forGetter(Entry::updatedAt))
			.apply(instance, Entry::new));

	private static final Codec<PrebuiltIndex> RECORD_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.intRange(1, CURRENT_SCHEMA_VERSION).fieldOf("schema_version").forGetter(PrebuiltIndex::schemaVersion),
			ENTRY_CODEC.listOf().fieldOf("entries").forGetter(PrebuiltIndex::entries))
			.apply(instance, PrebuiltIndex::new));

	public static final Codec<PrebuiltIndex> CODEC = RECORD_CODEC;

	public PrebuiltIndex {
		entries = List.copyOf(entries);
	}

	public static PrebuiltIndex empty() {
		return new PrebuiltIndex(CURRENT_SCHEMA_VERSION, List.of());
	}

	public Optional<Entry> entryFor(String cacheKey) {
		return entries.stream().filter(entry -> entry.cacheKey().equals(cacheKey)).findFirst();
	}

	/**
	 * True when the compile may be skipped. A {@code READY} entry whose cache directory was deleted still
	 * has to be rebuilt, so the caller supplies that existence check.
	 */
	public boolean isCompiled(String cacheKey, BooleanSupplier cachePresent) {
		return entryFor(cacheKey).filter(entry -> entry.status() == PrebuiltStatus.READY)
				.filter(entry -> cachePresent.getAsBoolean())
				.isPresent();
	}

	public PrebuiltIndex withEntry(Entry entry) {
		List<Entry> updated = new ArrayList<>(entries.size() + 1);
		boolean replaced = false;
		for (Entry existing : entries) {
			if (existing.cacheKey().equals(entry.cacheKey())) {
				updated.add(entry);
				replaced = true;
			} else {
				updated.add(existing);
			}
		}
		if (!replaced) {
			updated.add(entry);
		}
		return new PrebuiltIndex(schemaVersion, updated);
	}

	public PrebuiltIndex withoutEntry(String cacheKey) {
		List<Entry> kept = new ArrayList<>(entries.size());
		for (Entry entry : entries) {
			if (!entry.cacheKey().equals(cacheKey)) {
				kept.add(entry);
			}
		}
		return new PrebuiltIndex(schemaVersion, kept);
	}

	public void writeAtomic(Path file) throws IOException {
		JsonElement encoded = CODEC.encodeStart(JsonOps.INSTANCE, this)
				.getOrThrow(message -> new IOException("Invalid prebuilt index: " + message));
		AtomicFiles.writeAtomic(file, GSON.toJson(encoded).getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * A damaged index is only a lost cache hint, never a reason to refuse to start, so it degrades to an
	 * empty index and the caches get revalidated from their manifests instead.
	 */
	public static Optional<PrebuiltIndex> read(Path file) throws IOException {
		byte[] bytes = AtomicFiles.readIfPresent(file);
		if (bytes == null) {
			return Optional.of(empty());
		}
		try {
			JsonElement element = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
			return Optional.of(CODEC.parse(JsonOps.INSTANCE, element)
					.getOrThrow(message -> new IOException("invalid index: " + message)));
		} catch (IOException | com.google.gson.JsonParseException failure) {
			RogueEngine.LOGGER.warn("Ignoring unusable prebuilt index {}: {}", file, failure.getMessage());
			return Optional.empty();
		}
	}

	/**
	 * @param sourceId the {@code namespace:path} the source was imported or declared under
	 * @param cacheKey the directory name of the shared compile, {@code hash_anchor}
	 */
	public record Entry(String sourceId, String sourceHash, BlockPos anchor, String cacheKey,
			PrebuiltStatus status, int chunkTotal, Optional<String> error, long updatedAt) {
		public Entry {
			Objects.requireNonNull(sourceId, "sourceId");
			Objects.requireNonNull(sourceHash, "sourceHash");
			Objects.requireNonNull(anchor, "anchor");
			Objects.requireNonNull(cacheKey, "cacheKey");
			Objects.requireNonNull(status, "status");
			Objects.requireNonNull(error, "error");
		}

		public static Entry compiling(String sourceId, String sourceHash, BlockPos anchor, String cacheKey,
				int chunkTotal) {
			return new Entry(sourceId, sourceHash, anchor, cacheKey, PrebuiltStatus.COMPILING, chunkTotal,
					Optional.empty(), System.currentTimeMillis());
		}

		public static Entry ready(String sourceId, String sourceHash, BlockPos anchor, String cacheKey,
				int chunkTotal) {
			return new Entry(sourceId, sourceHash, anchor, cacheKey, PrebuiltStatus.READY, chunkTotal,
					Optional.empty(), System.currentTimeMillis());
		}

		public static Entry failed(String sourceId, String sourceHash, BlockPos anchor, String cacheKey,
				String message) {
			return new Entry(sourceId, sourceHash, anchor, cacheKey, PrebuiltStatus.FAILED, 0,
					Optional.of(message), System.currentTimeMillis());
		}
	}
}
