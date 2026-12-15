package spectrum255.rogueengine.map.prebuilt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.stream.Stream;

import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

/**
 * Brings an imported save layer to the running data version in one pass.
 *
 * <p>The source {@code *.mca} files are copied verbatim into {@code raw/} before a single chunk is
 * touched, so a bad upgrade across hundreds of data versions can always be redone from the copy instead
 * of re-importing the save.
 */
public final class DfuUpgrader {
	private static final String STORAGE_ID = "rogueengine-prebuilt";

	/** Seam for tests: the real implementation delegates to vanilla's data fixer. */
	public interface Fixer {
		CompoundTag update(DataFixTypes type, CompoundTag tag, int fromVersion, int toVersion);
	}

	private static final Fixer VANILLA = (type, tag, fromVersion, toVersion) ->
			type.update(DataFixers.getDataFixer(), tag, fromVersion, toVersion);

	private final int targetDataVersion;
	private final Fixer fixer;

	public DfuUpgrader(int targetDataVersion, Fixer fixer) {
		this.targetDataVersion = targetDataVersion;
		this.fixer = Objects.requireNonNull(fixer, "fixer");
	}

	public static DfuUpgrader forCurrentVersion() {
		return new DfuUpgrader(currentDataVersion(), VANILLA);
	}

	public static int currentDataVersion() {
		return SharedConstants.getCurrentVersion().dataVersion().version();
	}

	/**
	 * Vanilla builds the data fixer during bootstrap, which the loaders run after mod initialisation.
	 * The background queue uses this as its gate so a compile started at mod load simply waits instead of
	 * failing on a missing fixer.
	 */
	public static BooleanSupplier vanillaFixerReady() {
		return () -> {
			try {
				return DataFixers.getDataFixer() != null;
			} catch (RuntimeException notYet) {
				return false;
			}
		};
	}

	public static int sourceDataVersion(CompoundTag tag) {
		return tag.getIntOr("DataVersion", -1);
	}

	public int targetDataVersion() {
		return targetDataVersion;
	}

	public boolean needsUpgrade(int sourceDataVersion) {
		return sourceDataVersion != targetDataVersion;
	}

	/** Returns the tag untouched when the version already matches, so a current save costs nothing. */
	public CompoundTag upgrade(ChunkTranslator.Kind kind, CompoundTag tag, int sourceDataVersion) {
		if (!needsUpgrade(sourceDataVersion)) {
			return tag;
		}
		CompoundTag upgraded = fixer.update(typeFor(kind), tag, sourceDataVersion, targetDataVersion);
		upgraded.putInt("DataVersion", targetDataVersion);
		return upgraded;
	}

	private static DataFixTypes typeFor(ChunkTranslator.Kind kind) {
		return switch (kind) {
			case CHUNK -> DataFixTypes.CHUNK;
			case POI -> DataFixTypes.POI_CHUNK;
			case ENTITY -> DataFixTypes.ENTITY_CHUNK;
		};
	}

	/**
	 * Copies the raw layer, then reads, upgrades and translates every requested chunk into the shared
	 * prebuilt directory.
	 */
	public ChunkTranslator.Summary upgradeLayer(ChunkTranslator.Kind kind, ResourceKey<Level> dimension,
			Path sourceDirectory, Path rawDirectory, Path targetDirectory, List<ChunkPos> positions,
			int offsetChunksX, int offsetChunksZ, int sourceDataVersion, IntConsumer progress) throws IOException {
		copyRaw(sourceDirectory, rawDirectory);
		try {
			RegionStorageInfo info = new RegionStorageInfo(STORAGE_ID, dimension, kind.directory());
			Files.createDirectories(targetDirectory);
			try (RegionFileStorage source = new RegionFileStorage(info, sourceDirectory, false);
					RegionFileStorage target = new RegionFileStorage(info, targetDirectory, true)) {
				return ChunkTranslator.translate(source, target, positions, kind, offsetChunksX, offsetChunksZ,
						tag -> upgrade(kind, tag, sourceDataVersion), progress);
			}
		} catch (IOException | RuntimeException failure) {
			throw new IOException("Prebuilt " + kind.directory() + " upgrade failed for " + sourceDirectory,
					failure);
		}
	}

	/** Byte-for-byte copy of every region style file in the layer, including external chunk streams. */
	public int copyRaw(Path sourceDirectory, Path rawDirectory) throws IOException {
		if (!Files.isDirectory(sourceDirectory, LinkOption.NOFOLLOW_LINKS)) {
			return 0;
		}
		Files.createDirectories(rawDirectory);
		List<Path> files;
		try (Stream<Path> entries = Files.list(sourceDirectory)) {
			files = entries.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)).toList();
		}
		List<Path> copied = new ArrayList<>(files.size());
		try {
			for (Path file : files) {
				Path destination = rawDirectory.resolve(file.getFileName());
				Files.copy(file, destination, StandardCopyOption.REPLACE_EXISTING);
				copied.add(destination);
			}
		} catch (IOException failure) {
			for (Path destination : copied) {
				try {
					Files.deleteIfExists(destination);
				} catch (IOException cleanup) {
					failure.addSuppressed(cleanup);
				}
			}
			throw failure;
		}
		return files.size();
	}
}
