package spectrum255.rogueengine.map.prebuilt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import spectrum255.rogueengine.persistence.AtomicFiles;

/**
 * Materialises one box instance from the shared cache: terrain and poi are byte copies, and only the
 * small entity layer is rewritten per instance so entity UUIDs stay unique across dimensions.
 */
public final class PrebuiltPlacement {
	private static final int CHUNK_BLOCKS = 16;
	private static final String UUID_KEY = "UUID";
	private static final Pattern REGION_NAME = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
	private static final String STORAGE_ID = "rogueengine-prebuilt";

	private final Path cacheRoot;

	public PrebuiltPlacement(Path cacheRoot) {
		this.cacheRoot = cacheRoot.toAbsolutePath().normalize();
	}

	public Path cacheRoot() {
		return cacheRoot;
	}

	public Path cacheDirectory(String cacheKey) {
		return cacheRoot.resolve(PrebuiltManifest.requireUsableCacheKey(cacheKey));
	}

	public Optional<PrebuiltManifest> manifest(String cacheKey) throws IOException {
		return PrebuiltManifest.read(cacheDirectory(cacheKey).resolve(PrebuiltManifest.FILE_NAME));
	}

	/** @return the reason creation must refuse, or empty when the cache is usable */
	public Optional<String> rejectionReason(PrebuiltManifest manifest) {
		return switch (manifest.status()) {
			case READY -> Optional.empty();
			case COMPILING -> Optional.of("Prebuilt scene is compiling: " + manifest.progress());
			case FAILED -> Optional.of("Prebuilt scene failed: " + manifest.error().orElse("unknown cause"));
		};
	}

	/**
	 * @param sourceDirectory the imported area, which still owns the untranslated entity layer
	 * @param dimensionDirectory the box dimension folder vanilla will load
	 */
	public Result place(PrebuiltManifest manifest, Path sourceDirectory, ResourceKey<Level> dimension,
			Path dimensionDirectory, UUID instanceId) throws IOException {
		Objects.requireNonNull(manifest, "manifest");
		if (manifest.status() != PrebuiltStatus.READY) {
			throw new IOException(rejectionReason(manifest).orElse("prebuilt scene is not usable"));
		}
		Path cache = cacheDirectory(manifest.cacheKey());
		int copied = copyLayer(cache, dimensionDirectory, ChunkTranslator.Kind.CHUNK)
				+ copyLayer(cache, dimensionDirectory, ChunkTranslator.Kind.POI);
		int entities = placeEntities(sourceDirectory.resolve(ChunkTranslator.Kind.ENTITY.directory()),
				dimensionDirectory.resolve(ChunkTranslator.Kind.ENTITY.directory()), dimension,
				manifest.anchor(), instanceId);
		return new Result(copied, entities);
	}

	/**
	 * Runs the copy plus the entity rewrite off the tick thread: even though it is only seconds of work for
	 * a large area, the dimension must not be created before the files are in place.
	 */
	public CompletableFuture<Result> placeAsync(PrebuiltManifest manifest, Path sourceDirectory,
			ResourceKey<Level> dimension, Path dimensionDirectory, UUID instanceId) {
		CompletableFuture<Result> future = new CompletableFuture<>();
		Thread worker = new Thread(() -> {
			try {
				future.complete(place(manifest, sourceDirectory, dimension, dimensionDirectory, instanceId));
			} catch (Throwable failure) {
				future.completeExceptionally(failure);
			}
		}, "rogueengine-prebuilt-place");
		worker.setDaemon(true);
		worker.start();
		return future;
	}

	private int copyLayer(Path cache, Path dimensionDirectory, ChunkTranslator.Kind kind) throws IOException {
		Path source = cache.resolve(kind.directory());
		if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
			return 0;
		}
		Path target = dimensionDirectory.resolve(kind.directory());
		Files.createDirectories(target);
		List<Path> files;
		try (Stream<Path> entries = Files.list(source)) {
			files = entries.filter(PrebuiltPlacement::isStorageFile).toList();
		}
		for (Path file : files) {
			Files.copy(file, target.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING,
					StandardCopyOption.COPY_ATTRIBUTES);
		}
		return files.size();
	}

	/** Region files plus the external chunk streams vanilla may spill oversized chunks into. */
	private static boolean isStorageFile(Path file) {
		if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
			return false;
		}
		String name = file.getFileName().toString();
		return name.endsWith(".mca") || name.endsWith(".mca.nbt");
	}

	private int placeEntities(Path source, Path target, ResourceKey<Level> dimension, BlockPos anchor,
			UUID instanceId) throws IOException {
		if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
			return 0;
		}
		List<ChunkPos> stored = storedChunks(source);
		if (stored.isEmpty()) {
			return 0;
		}
		Files.createDirectories(target);
		int offsetChunksX = Math.floorDiv(anchor.getX(), CHUNK_BLOCKS);
		int offsetChunksZ = Math.floorDiv(anchor.getZ(), CHUNK_BLOCKS);
		RegionStorageInfo info = new RegionStorageInfo(STORAGE_ID, dimension,
				ChunkTranslator.Kind.ENTITY.directory());
		int entities = 0;
		try (RegionFileStorage from = new RegionFileStorage(info, source, false);
				RegionFileStorage to = new RegionFileStorage(info, target, true)) {
			for (ChunkPos pos : stored) {
				CompoundTag chunk = from.read(pos);
				if (chunk == null) {
					continue;
				}
				ChunkPos moved = new ChunkPos(pos.x() + offsetChunksX, pos.z() + offsetChunksZ);
				chunk.putIntArray("Position", new int[] {moved.x(), moved.z()});
				entities += translateEntities(chunk.getListOrEmpty("Entities"), anchor, instanceId);
				to.write(moved, chunk);
			}
		}
		return entities;
	}

	/**
	 * Every chunk slot of the region files that exist. Missing chunks read back as null and are skipped,
	 * which is cheaper than decoding the region header by hand.
	 */
	static List<ChunkPos> storedChunks(Path layerDirectory) throws IOException {
		List<ChunkPos> positions = new ArrayList<>();
		try (Stream<Path> files = Files.list(layerDirectory)) {
			List<int[]> regions = files.map(path -> path.getFileName().toString()).map(REGION_NAME::matcher)
					.filter(Matcher::matches)
					.map(matcher -> new int[] {Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2))})
					.toList();
			for (int[] region : regions) {
				ChunkPos min = ChunkPos.minFromRegion(region[0], region[1]);
				ChunkPos max = ChunkPos.maxFromRegion(region[0], region[1]);
				ChunkPos.rangeClosed(min, max).forEach(positions::add);
			}
		}
		return positions;
	}

	/**
	 * Rewrites the entity position and every stored UUID below it. Deriving from
	 * {@code (instanceId, original)} is deterministic, so passenger references land on the same new UUID
	 * without needing a lookup table.
	 */
	private static int translateEntities(ListTag entities, BlockPos anchor, UUID instanceId) {
		int count = 0;
		for (Tag element : entities) {
			if (element instanceof CompoundTag entity) {
				shiftPosition(entity, anchor.getX(), anchor.getZ());
				deriveUuids(entity, instanceId);
				count++;
			}
		}
		return count;
	}

	private static void shiftPosition(CompoundTag entity, int offsetX, int offsetZ) {
		ListTag pos = entity.getListOrEmpty("Pos");
		if (pos.size() < 3) {
			return;
		}
		pos.set(0, DoubleTag.valueOf(pos.getDoubleOr(0, 0.0D) + offsetX));
		pos.set(2, DoubleTag.valueOf(pos.getDoubleOr(2, 0.0D) + offsetZ));
	}

	private static void deriveUuids(CompoundTag holder, UUID instanceId) {
		for (String key : List.copyOf(holder.keySet())) {
			rewriteUuid(holder, key, instanceId);
			Tag value = holder.get(key);
			if (value instanceof CompoundTag nested) {
				deriveUuids(nested, instanceId);
			} else if (value instanceof ListTag list) {
				deriveUuids(list, instanceId);
			}
		}
	}

	private static void deriveUuids(ListTag list, UUID instanceId) {
		for (Tag element : list) {
			if (element instanceof CompoundTag nested) {
				deriveUuids(nested, instanceId);
			} else if (element instanceof ListTag nested) {
				deriveUuids(nested, instanceId);
			}
		}
	}

	private static void rewriteUuid(CompoundTag holder, String key, UUID instanceId) {
		if (!UUID_KEY.equals(key)) {
			return;
		}
		if (holder.get(key) instanceof IntArrayTag parts && parts.size() == 4) {
			UUID original = fromParts(parts.getAsIntArray());
			holder.putIntArray(UUID_KEY, parts(derived(instanceId, original)));
		}
	}

	static UUID derived(UUID instanceId, UUID original) {
		return UUID.nameUUIDFromBytes((instanceId + ":" + original).getBytes(StandardCharsets.UTF_8));
	}

	static int[] parts(UUID uuid) {
		return new int[] {(int) (uuid.getMostSignificantBits() >> 32), (int) uuid.getMostSignificantBits(),
				(int) (uuid.getLeastSignificantBits() >> 32), (int) uuid.getLeastSignificantBits()};
	}

	static UUID fromParts(int[] parts) {
		long most = ((long) parts[0] << 32) | (parts[1] & 0xFFFFFFFFL);
		long least = ((long) parts[2] << 32) | (parts[3] & 0xFFFFFFFFL);
		return new UUID(most, least);
	}

	/**
	 * PREBUILT scene coordinates, including the spawn, stay in source absolute space: the anchor turns them
	 * into positions inside the box dimension.
	 */
	public static BlockPos worldSpawn(BlockPos sourceSpawn, BlockPos anchor) {
		return sourceSpawn.offset(anchor);
	}

	/** Removes a whole dimension directory so a prebuilt reset can start from the shared cache again. */
	public static void deleteDirectory(Path directory) throws IOException {
		if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
			return;
		}
		try (Stream<Path> paths = Files.walk(directory)) {
			for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
				// A dimension that was just unloaded can still hold a closing file handle for a moment.
				AtomicFiles.deleteWithRetry(path);
			}
		}
	}

	/**
	 * @param copiedFiles region and poi files copied verbatim out of the shared cache
	 * @param entities entity records rewritten for this instance
	 */
	public record Result(int copiedFiles, int entities) {
	}
}
