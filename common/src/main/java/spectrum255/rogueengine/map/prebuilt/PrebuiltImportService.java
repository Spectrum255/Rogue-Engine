package spectrum255.rogueengine.map.prebuilt;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import spectrum255.rogueengine.map.MapScene;
import spectrum255.rogueengine.map.SafeZipExtractor;
import spectrum255.rogueengine.map.SavedWorldPaths;
import spectrum255.rogueengine.persistence.AtomicFiles;

/**
 * Copies one save rectangle into the instance level source area and records what it became, so every
 * later compile reuses that record instead of re-reading the save.
 *
 * <p>Unlike the snapshot importer this deliberately accepts an older {@code DataVersion}: bringing the
 * chunks up to date is exactly what the background compile does, and the raw copies it keeps make a bad
 * upgrade reversible.
 */
public final class PrebuiltImportService {
	private static final int MAX_REGION_FILES = 4096;
	private static final int REGION_CHUNKS = 32;
	private static final long MAX_SOURCE_BYTES = 4L * 1024 * 1024 * 1024;
	private static final int MAX_LEVEL_DATA_BYTES = 16 * 1024 * 1024;
	private static final int CHUNK_BLOCKS = 16;
	private static final int SECTION_BLOCKS = 16;
	private static final String STORAGE_ID = "rogueengine-prebuilt";
	private static final List<ChunkTranslator.Kind> LAYERS = List.of(ChunkTranslator.Kind.CHUNK,
			ChunkTranslator.Kind.POI, ChunkTranslator.Kind.ENTITY);

	private final Path sourceRoot;
	private final Path tempRoot;
	private final PrebuiltScheduler scheduler;

	public PrebuiltImportService(Path sourceRoot, Path tempRoot, PrebuiltScheduler scheduler) {
		this.sourceRoot = sourceRoot.toAbsolutePath().normalize();
		this.tempRoot = tempRoot.toAbsolutePath().normalize();
		this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
	}

	/**
	 * @param source the record that was written next to the copied layers
	 * @param files the layer relative names that were copied
	 * @param queued whether the background compile accepted the new source
	 */
	public record Imported(PrebuiltSource source, List<String> files, long bytes, boolean queued) {
		public Imported {
			files = List.copyOf(files);
		}
	}

	/**
	 * @param fromChunk to in chunk units, both inclusive
	 * @param anchorChunkX the whole chunk shift the compile will apply, stored as blocks
	 */
	public Imported importArea(Identifier id, Path worldSource, ResourceKey<Level> dimension, int fromChunkX,
			int fromChunkZ, int toChunkX, int toChunkZ, int anchorChunkX, int anchorChunkZ) throws IOException {
		Objects.requireNonNull(id, "id");
		Objects.requireNonNull(worldSource, "worldSource");
		Objects.requireNonNull(dimension, "dimension");
		if (toChunkX < fromChunkX || toChunkZ < fromChunkZ) {
			throw new IllegalArgumentException("Chunk rectangle is inverted");
		}
		if (regionCount(fromChunkX, fromChunkZ, toChunkX, toChunkZ) > MAX_REGION_FILES) {
			throw new IllegalArgumentException("Rectangle spans too many region files");
		}
		List<String> names = regionNames(fromChunkX, fromChunkZ, toChunkX, toChunkZ);
		Path normalized = worldSource.toAbsolutePath().normalize();
		Path temp = null;
		try {
			Path worldRoot = normalized;
			if (isZip(normalized)) {
				temp = tempRoot.resolve(UUID.randomUUID().toString());
				SafeZipExtractor.extract(normalized, temp, allowedEntries(normalized, dimension, names));
				worldRoot = findWorldRoot(temp);
			}
			if (!Files.isDirectory(worldRoot, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("Import source does not exist: " + normalized);
			}
			return copyAndRecord(id, worldRoot, dimension, names, fromChunkX, fromChunkZ, toChunkX, toChunkZ,
					anchorChunkX, anchorChunkZ);
		} finally {
			if (temp != null) {
				PrebuiltPlacement.deleteDirectory(temp);
			}
		}
	}

	private Imported copyAndRecord(Identifier id, Path worldRoot, ResourceKey<Level> dimension, List<String> names,
			int fromChunkX, int fromChunkZ, int toChunkX, int toChunkZ, int anchorChunkX, int anchorChunkZ)
			throws IOException {
		Path target = PrebuiltSource.directory(sourceRoot, id);
		AtomicFiles.verifyManagedPath(sourceRoot, target);
		PrebuiltPlacement.deleteDirectory(target);
		Path dimensionRoot = SavedWorldPaths.dimensionFolder(worldRoot, dimension).getParent();
		if (!Files.isDirectory(dimensionRoot.resolve(ChunkTranslator.Kind.CHUNK.directory()),
				LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Source dimension has no region directory");
		}
		MessageDigest digest = sha256();
		List<String> copied = new ArrayList<>();
		long bytes = 0;
		int dataVersion = -1;
		int lowestSectionY = Integer.MAX_VALUE;
		int highestSectionY = Integer.MIN_VALUE;
		for (ChunkTranslator.Kind kind : LAYERS) {
			Path from = dimensionRoot.resolve(kind.directory());
			if (!Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS)) {
				continue;
			}
			Path to = target.resolve(kind.directory());
			Files.createDirectories(to);
			for (String name : names) {
				Path file = from.resolve(name);
				if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
					continue;
				}
				bytes += Files.size(file);
				if (bytes > MAX_SOURCE_BYTES) {
					throw new IOException("Import area exceeds " + MAX_SOURCE_BYTES + " bytes");
				}
				Path destination = to.resolve(name);
				Files.copy(file, destination);
				copied.add(kind.directory() + "/" + name);
				if (kind == ChunkTranslator.Kind.ENTITY) {
					continue;
				}
				// Only region and poi make up the shared layer, so the entities never enter the hash.
				update(digest, destination);
				if (kind == ChunkTranslator.Kind.CHUNK) {
					int[] measured = measure(to, dimension, fromChunkX, fromChunkZ);
					if (measured != null) {
						lowestSectionY = Math.min(lowestSectionY, measured[0]);
						highestSectionY = Math.max(highestSectionY, measured[1]);
						if (dataVersion < 0) {
							dataVersion = measured[2];
						}
					}
				}
			}
		}
		if (copied.isEmpty()) {
			throw new IOException("The source save holds none of the requested region files");
		}
		if (dataVersion < 0) {
			dataVersion = levelDataVersion(worldRoot);
		}
		int minY = lowestSectionY == Integer.MAX_VALUE ? 0 : lowestSectionY * SECTION_BLOCKS;
		int maxY = highestSectionY == Integer.MIN_VALUE ? SECTION_BLOCKS - 1 : highestSectionY * SECTION_BLOCKS
				+ SECTION_BLOCKS - 1;
		PrebuiltSource source = new PrebuiltSource(id, HexFormat.of().formatHex(digest.digest()),
				new BlockPos(anchorChunkX * CHUNK_BLOCKS, 0, anchorChunkZ * CHUNK_BLOCKS),
				new MapScene.SceneBounds(new BlockPos(fromChunkX * CHUNK_BLOCKS, minY, fromChunkZ * CHUNK_BLOCKS),
						new BlockPos(toChunkX * CHUNK_BLOCKS + CHUNK_BLOCKS - 1, maxY,
								toChunkZ * CHUNK_BLOCKS + CHUNK_BLOCKS - 1)),
				dimension.identifier().toString(), dataVersion);
		Files.createDirectories(target);
		source.writeAtomic(target);
		return new Imported(source, copied, bytes, scheduler.queueImportedSource(source));
	}

	/** One pass over a single chunk is enough to learn its section range and stored data version. */
	private int[] measure(Path layerDirectory, ResourceKey<Level> dimension, int chunkX, int chunkZ) {
		RegionStorageInfo info = new RegionStorageInfo(STORAGE_ID, dimension,
				ChunkTranslator.Kind.CHUNK.directory());
		try (RegionFileStorage storage = new RegionFileStorage(info, layerDirectory, false)) {
			CompoundTag chunk = storage.read(new ChunkPos(chunkX, chunkZ));
			if (chunk == null) {
				return null;
			}
			int lowest = ChunkTranslator.lowestSectionY(chunk);
			int highest = ChunkTranslator.highestContentSectionY(chunk);
			return new int[] {lowest, highest, chunk.getIntOr("DataVersion", -1)};
		} catch (IOException | RuntimeException failure) {
			return null;
		}
	}

	/**
	 * How many region files {@link #regionNames} would produce, counted without building the list. A rectangle
	 * arrives as four command integers, and one that spans the whole coordinate range would allocate hundreds of
	 * millions of names before a list-sized check could reject it.
	 */
	private static long regionCount(int fromChunkX, int fromChunkZ, int toChunkX, int toChunkZ) {
		long regionsX = Math.floorDiv(toChunkX, REGION_CHUNKS) - Math.floorDiv(fromChunkX, REGION_CHUNKS) + 1L;
		long regionsZ = Math.floorDiv(toChunkZ, REGION_CHUNKS) - Math.floorDiv(fromChunkZ, REGION_CHUNKS) + 1L;
		return regionsX * regionsZ;
	}

	private static List<String> regionNames(int fromChunkX, int fromChunkZ, int toChunkX, int toChunkZ) {
		List<String> names = new ArrayList<>();
		for (int regionX = Math.floorDiv(fromChunkX, REGION_CHUNKS); regionX <= Math.floorDiv(toChunkX, REGION_CHUNKS); regionX++) {
			for (int regionZ = Math.floorDiv(fromChunkZ, REGION_CHUNKS); regionZ <= Math.floorDiv(toChunkZ, REGION_CHUNKS); regionZ++) {
				names.add("r." + regionX + "." + regionZ + ".mca");
			}
		}
		return names;
	}

	/**
	 * The archive may wrap the save in a top level folder, so entries are matched by their trailing
	 * {@code <layer>/<file>} path rather than by an assumed prefix.
	 */
	private static Set<String> allowedEntries(Path zip, ResourceKey<Level> dimension, List<String> names)
			throws IOException {
		List<String> suffixes = new ArrayList<>();
		for (ChunkTranslator.Kind kind : LAYERS) {
			String directory = layerRelativePath(dimension, kind);
			for (String name : names) {
				suffixes.add(directory + "/" + name);
			}
		}
		Set<String> allowed = new LinkedHashSet<>();
		try (java.util.zip.ZipFile archive = new java.util.zip.ZipFile(zip.toFile())) {
			var entries = archive.entries();
			while (entries.hasMoreElements()) {
				String name = entries.nextElement().getName().replace('\\', '/');
				if (name.equals("level.dat") || name.endsWith("/level.dat")) {
					allowed.add(name);
					continue;
				}
				for (String suffix : suffixes) {
					if (name.equals(suffix) || name.endsWith("/" + suffix)) {
						allowed.add(name);
						break;
					}
				}
			}
		}
		return allowed;
	}

	private static String layerRelativePath(ResourceKey<Level> dimension, ChunkTranslator.Kind kind) {
		return SavedWorldPaths.dimensionFolder(Path.of(""), dimension).resolveSibling(kind.directory()).toString()
				.replace('\\', '/');
	}

	/** A zipped save may wrap everything in a single top level folder; find the one holding level.dat. */
	private static Path findWorldRoot(Path extracted) throws IOException {
		if (Files.isRegularFile(extracted.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)) {
			return extracted;
		}
		try (var children = Files.list(extracted)) {
			for (Path child : children.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)).toList()) {
				if (Files.isRegularFile(child.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)) {
					return child;
				}
				Path nested = child.resolve("world");
				if (Files.isDirectory(nested, LinkOption.NOFOLLOW_LINKS)
						&& Files.isRegularFile(nested.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)) {
					return nested;
				}
			}
		}
		return extracted;
	}

	private static boolean isZip(Path path) {
		return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
				&& path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip");
	}

	private static int levelDataVersion(Path worldRoot) {
		Path levelData = worldRoot.resolve("level.dat");
		if (!Files.isRegularFile(levelData, LinkOption.NOFOLLOW_LINKS)) {
			return SharedConstants.getCurrentVersion().dataVersion().version();
		}
		try (InputStream input = Files.newInputStream(levelData)) {
			CompoundTag tag = NbtIo.readCompressed(input, NbtAccounter.create(MAX_LEVEL_DATA_BYTES));
			CompoundTag data = tag.get("Data") instanceof CompoundTag nested ? nested : tag;
			return data.getIntOr("DataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
		} catch (IOException failure) {
			return SharedConstants.getCurrentVersion().dataVersion().version();
		}
	}

	private static void update(MessageDigest digest, Path file) throws IOException {
		try (InputStream input = Files.newInputStream(file)) {
			byte[] buffer = new byte[64 * 1024];
			int read;
			while ((read = input.read(buffer)) > 0) {
				digest.update(buffer, 0, read);
			}
		}
	}

	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is unavailable", exception);
		}
	}
}
