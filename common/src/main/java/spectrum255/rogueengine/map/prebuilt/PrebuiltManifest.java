package spectrum255.rogueengine.map.prebuilt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import spectrum255.rogueengine.map.MapScene;
import spectrum255.rogueengine.persistence.AtomicFiles;

/**
 * Metadata describing one shared prebuilt compile. The {@code READY} manifest is written last, so its
 * presence is the single signal that the copied {@code region/} and {@code poi/} layers are complete.
 */
public record PrebuiltManifest(
		int schemaVersion,
		String sourceHash,
		BlockPos anchor,
		MapScene.SceneBounds bounds,
		int sourceDataVersion,
		int chunkTotal,
		int chunkDone,
		PrebuiltStatus status,
		Optional<String> error) {
	public static final String FILE_NAME = "manifest.json";
	public static final int CURRENT_SCHEMA_VERSION = 1;
	private static final int CHUNK_BLOCKS = 16;
	private static final Pattern CACHE_KEY_SHAPE = Pattern.compile("[0-9a-f]+_-?\\d+_-?\\d+_-?\\d+");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	static final Codec<MapScene.SceneBounds> BOUNDS_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			BlockPos.CODEC.fieldOf("min").forGetter(MapScene.SceneBounds::min),
			BlockPos.CODEC.fieldOf("max").forGetter(MapScene.SceneBounds::max))
			.apply(instance, MapScene.SceneBounds::new));

	private static final Codec<PrebuiltManifest> RECORD_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.intRange(1, CURRENT_SCHEMA_VERSION).fieldOf("schema_version").forGetter(PrebuiltManifest::schemaVersion),
			Codec.STRING.fieldOf("source_hash").forGetter(PrebuiltManifest::sourceHash),
			BlockPos.CODEC.fieldOf("anchor").forGetter(PrebuiltManifest::anchor),
			BOUNDS_CODEC.fieldOf("bounds").forGetter(PrebuiltManifest::bounds),
			Codec.INT.fieldOf("source_data_version").forGetter(PrebuiltManifest::sourceDataVersion),
			Codec.intRange(0, Integer.MAX_VALUE).fieldOf("chunk_total").forGetter(PrebuiltManifest::chunkTotal),
			Codec.intRange(0, Integer.MAX_VALUE).fieldOf("chunk_done").forGetter(PrebuiltManifest::chunkDone),
			PrebuiltStatus.CODEC.fieldOf("status").forGetter(PrebuiltManifest::status),
			Codec.STRING.xmap(Optional::of, Optional::get).optionalFieldOf("error", Optional.empty())
					.forGetter(PrebuiltManifest::error))
			.apply(instance, PrebuiltManifest::new));

	public static final Codec<PrebuiltManifest> CODEC = RECORD_CODEC.validate(PrebuiltManifest::validate);

	public PrebuiltManifest {
		Objects.requireNonNull(anchor, "anchor");
		Objects.requireNonNull(bounds, "bounds");
		Objects.requireNonNull(status, "status");
		Objects.requireNonNull(error, "error");
	}

	public static PrebuiltManifest compiling(String sourceHash, BlockPos anchor, MapScene.SceneBounds bounds,
			int sourceDataVersion, int chunkTotal) {
		return new PrebuiltManifest(CURRENT_SCHEMA_VERSION, sourceHash, anchor, bounds, sourceDataVersion,
				chunkTotal, 0, PrebuiltStatus.COMPILING, Optional.empty());
	}

	public DataResult<PrebuiltManifest> validate() {
		if (schemaVersion != CURRENT_SCHEMA_VERSION) {
			return DataResult.error(() -> "Unsupported prebuilt manifest schema_version: " + schemaVersion);
		}
		if (sourceHash.isBlank()) {
			return DataResult.error(() -> "Prebuilt manifest requires a source hash");
		}
		if (anchor.getY() != 0) {
			return DataResult.error(() -> "Prebuilt anchor must not shift vertically, got y=" + anchor.getY());
		}
		if (Math.floorMod(anchor.getX(), CHUNK_BLOCKS) != 0 || Math.floorMod(anchor.getZ(), CHUNK_BLOCKS) != 0) {
			return DataResult.error(() -> "Prebuilt anchor must be chunk aligned: " + anchor);
		}
		if (!bounds.valid(MapScene.MAX_PREBUILT_SIZE)) {
			return DataResult.error(() -> "Prebuilt bounds are invalid or exceed " + MapScene.MAX_PREBUILT_SIZE
					+ " blocks per axis");
		}
		if (chunkTotal < 0 || chunkDone < 0) {
			return DataResult.error(() -> "Prebuilt progress must not be negative, got " + chunkDone + "/" + chunkTotal);
		}
		if (chunkDone > chunkTotal) {
			return DataResult.error(() -> "Prebuilt progress " + chunkDone + " exceeds total " + chunkTotal);
		}
		if (status == PrebuiltStatus.READY && chunkDone != chunkTotal) {
			return DataResult.error(() -> "Prebuilt manifest can only be ready at full progress, got "
					+ chunkDone + "/" + chunkTotal);
		}
		if (status == PrebuiltStatus.FAILED && error.isEmpty()) {
			return DataResult.error(() -> "Failed prebuilt manifest requires an error message");
		}
		if (status != PrebuiltStatus.FAILED && error.isPresent()) {
			return DataResult.error(() -> "Only a failed prebuilt manifest may carry an error message");
		}
		return DataResult.success(this);
	}

	/**
	 * Directory name for the shared compile; a different anchor is a different compile by design. The spec
	 * spelled this {@code hash:anchor}, but {@code :} is illegal in a Windows path segment, so the separator
	 * is a single underscore here.
	 */
	public String cacheKey() {
		return cacheKeyFor(sourceHash, anchor);
	}

	public static String cacheKeyFor(String sourceHash, BlockPos anchor) {
		return sourceHash + "_" + anchor.getX() + "_" + anchor.getY() + "_" + anchor.getZ();
	}

	/**
	 * Whether a key can be used as the single directory name that a cache key is. {@code SceneSelectionSnapshot}
	 * applies the same shape to the copy it stores in the journal; this is the check for keys that arrive from
	 * an index or a manifest on disk, where a {@code ..} would aim compile and prune writes outside the cache.
	 */
	public static boolean isUsableCacheKey(String cacheKey) {
		return cacheKey != null && CACHE_KEY_SHAPE.matcher(cacheKey).matches();
	}

	public static String requireUsableCacheKey(String cacheKey) {
		if (!isUsableCacheKey(cacheKey)) {
			throw new IllegalArgumentException("Prebuilt cache key is not a usable directory name: " + cacheKey);
		}
		return cacheKey;
	}

	/**
	 * Replaces the declared vertical extent with the one the compile actually measured, so creation can
	 * refuse a dimension type that is too short without re-reading the terrain.
	 */
	public PrebuiltManifest withMeasuredHeight(int lowestSectionY, int highestContentSectionY) {
		MapScene.SceneBounds measured = new MapScene.SceneBounds(
				new BlockPos(bounds.min().getX(), lowestSectionY * CHUNK_BLOCKS, bounds.min().getZ()),
				new BlockPos(bounds.max().getX(), highestContentSectionY * CHUNK_BLOCKS + CHUNK_BLOCKS - 1,
						bounds.max().getZ()));
		return new PrebuiltManifest(schemaVersion, sourceHash, anchor, measured, sourceDataVersion, chunkTotal,
				chunkDone, status, error);
	}

	public boolean isReady() {
		return status == PrebuiltStatus.READY;
	}

	/** The source absolute bounds expanded to the chunk rectangle that covers them. */
	public List<ChunkPos> chunks() {
		return chunksWithin(bounds);
	}

	public static List<ChunkPos> chunksWithin(MapScene.SceneBounds bounds) {
		ChunkPos min = new ChunkPos(Math.floorDiv(bounds.min().getX(), CHUNK_BLOCKS),
				Math.floorDiv(bounds.min().getZ(), CHUNK_BLOCKS));
		ChunkPos max = new ChunkPos(Math.floorDiv(bounds.max().getX(), CHUNK_BLOCKS),
				Math.floorDiv(bounds.max().getZ(), CHUNK_BLOCKS));
		return ChunkPos.rangeClosed(min, max).toList();
	}

	public String progress() {
		return chunkDone + "/" + chunkTotal + " chunks";
	}

	public PrebuiltManifest withChunkDone(int done) {
		if (status != PrebuiltStatus.COMPILING) {
			throw new IllegalStateException("Only a compiling prebuilt manifest reports progress, got " + status);
		}
		return new PrebuiltManifest(schemaVersion, sourceHash, anchor, bounds, sourceDataVersion, chunkTotal,
				done, status, error);
	}

	public PrebuiltManifest toReady() {
		return transition(PrebuiltStatus.READY, Optional.empty());
	}

	public PrebuiltManifest toFailed(String message) {
		return transition(PrebuiltStatus.FAILED, Optional.of(message));
	}

	/** Restarting after a failure starts from an empty compile, which is only legal from {@code FAILED}. */
	public PrebuiltManifest toCompiling(int newChunkTotal) {
		if (!status.canTransitionTo(PrebuiltStatus.COMPILING)) {
			throw new IllegalStateException("Illegal prebuilt transition " + status + " -> COMPILING");
		}
		return new PrebuiltManifest(schemaVersion, sourceHash, anchor, bounds, sourceDataVersion, newChunkTotal,
				0, PrebuiltStatus.COMPILING, Optional.empty());
	}

	private PrebuiltManifest transition(PrebuiltStatus next, Optional<String> nextError) {
		if (!status.canTransitionTo(next)) {
			throw new IllegalStateException("Illegal prebuilt transition " + status + " -> " + next);
		}
		return new PrebuiltManifest(schemaVersion, sourceHash, anchor, bounds, sourceDataVersion, chunkTotal,
				next == PrebuiltStatus.READY ? chunkTotal : chunkDone, next, nextError);
	}

	public void writeAtomic(Path file) throws IOException {
		JsonElement encoded = CODEC.encodeStart(JsonOps.INSTANCE, this)
				.getOrThrow(message -> new IOException("Invalid prebuilt manifest: " + message));
		AtomicFiles.writeAtomic(file, GSON.toJson(encoded).getBytes(StandardCharsets.UTF_8));
	}

	public static Optional<PrebuiltManifest> read(Path file) throws IOException {
		byte[] bytes = AtomicFiles.readIfPresent(file);
		if (bytes == null) {
			return Optional.empty();
		}
		JsonElement element = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
		return Optional.of(CODEC.parse(JsonOps.INSTANCE, element)
				.getOrThrow(message -> new IOException("Corrupt prebuilt manifest " + file + ": " + message)));
	}
}
