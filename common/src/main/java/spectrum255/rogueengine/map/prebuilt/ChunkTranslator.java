package spectrum255.rogueengine.map.prebuilt;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.function.IntConsumer;
import java.util.function.UnaryOperator;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;

/**
 * Moves chunk and POI data by whole chunks so the shared prebuilt layer can be copied verbatim later.
 *
 * <p>The rewritten tags are handed to {@link RegionFileStorage#write} instead of being packed into raw
 * region bytes: vanilla then owns the 4 KiB sector index, which removes the risk of an index that
 * disagrees with the stored {@code xPos}/{@code zPos}.
 */
public final class ChunkTranslator {
	private static final int SECTION_BLOCKS = 16;
	private static final Set<String> AIR_NAMES = Set.of("minecraft:air", "minecraft:cave_air", "minecraft:void_air");

	private ChunkTranslator() {
	}

	public enum Kind {
		CHUNK("region"),
		POI("poi"),
		ENTITY("entities");

		private final String directory;

		Kind(String directory) {
			this.directory = directory;
		}

		/** Storage type and directory name vanilla uses for this layer inside a dimension folder. */
		public String directory() {
			return directory;
		}
	}

	/**
	 * @param chunksTranslated number of source chunks that existed and were written at the new position
	 * @param lowestSectionY lowest stored section index, used to check the target dimension's bottom
	 * @param highestContentSectionY highest section index whose block palette is not only air
	 */
	public record Summary(int chunksTranslated, int lowestSectionY, int highestContentSectionY) {
	}

	public static Summary translate(RegionFileStorage source, RegionFileStorage target,
			Iterable<ChunkPos> positions, Kind kind, int offsetChunksX, int offsetChunksZ) throws IOException {
		return translate(source, target, positions, kind, offsetChunksX, offsetChunksZ,
				UnaryOperator.identity(), done -> {
				});
	}

	/**
	 * Same walk with a per chunk rewrite hook, so the DFU upgrade can run inside the single pass over the
	 * source instead of reading every chunk twice.
	 */
	public static Summary translate(RegionFileStorage source, RegionFileStorage target,
			Iterable<ChunkPos> positions, Kind kind, int offsetChunksX, int offsetChunksZ,
			UnaryOperator<CompoundTag> rewriter, IntConsumer progress) throws IOException {
		if (kind == Kind.ENTITY) {
			// Entity chunks carry their own UUID space and are translated per instance instead.
			throw new IllegalArgumentException("Entity chunks are not part of the shared prebuilt layer");
		}
		int translated = 0;
		int lowestSectionY = Integer.MAX_VALUE;
		int highestContentSectionY = Integer.MIN_VALUE;
		for (ChunkPos pos : positions) {
			CompoundTag stored = source.read(pos);
			if (stored == null) {
				continue;
			}
			CompoundTag upgraded = rewriter.apply(stored);
			CompoundTag moved = kind == Kind.POI
					? translatePoi(upgraded, offsetChunksX, offsetChunksZ)
					: translateChunk(upgraded, offsetChunksX, offsetChunksZ);
			if (kind == Kind.CHUNK) {
				lowestSectionY = Math.min(lowestSectionY, lowestSectionY(moved));
				highestContentSectionY = Math.max(highestContentSectionY, highestContentSectionY(moved));
			}
			target.write(new ChunkPos(pos.x() + offsetChunksX, pos.z() + offsetChunksZ), moved);
			translated++;
			progress.accept(translated);
		}
		// The caller reads the produced files back, so the pending writes must reach disk first.
		target.flush();
		return new Summary(translated,
				lowestSectionY == Integer.MAX_VALUE ? 0 : lowestSectionY,
				highestContentSectionY == Integer.MIN_VALUE ? 0 : highestContentSectionY);
	}

	/** Rewrites every horizontal coordinate a chunk carries; section {@code Y} values stay untouched. */
	static CompoundTag translateChunk(CompoundTag source, int offsetChunksX, int offsetChunksZ) {
		CompoundTag tag = source.copy();
		int shiftX = offsetChunksX * SECTION_BLOCKS;
		int shiftZ = offsetChunksZ * SECTION_BLOCKS;
		tag.putInt("xPos", tag.getIntOr("xPos", 0) + offsetChunksX);
		tag.putInt("zPos", tag.getIntOr("zPos", 0) + offsetChunksZ);
		for (Tag element : tag.getListOrEmpty("block_entities")) {
			if (element instanceof CompoundTag blockEntity && blockEntity.contains("x") && blockEntity.contains("z")) {
				blockEntity.putInt("x", blockEntity.getIntOr("x", 0) + shiftX);
				blockEntity.putInt("z", blockEntity.getIntOr("z", 0) + shiftZ);
			}
		}
		shiftPositions(tag, "block_ticks", shiftX, shiftZ);
		shiftPositions(tag, "fluid_ticks", shiftX, shiftZ);
		return tag;
	}

	/**
	 * A 26.3 poi chunk records no chunk coordinates of its own: {@code Sections} is keyed by the section
	 * index inside the chunk, so only each record's block position has to move.
	 */
	static CompoundTag translatePoi(CompoundTag source, int offsetChunksX, int offsetChunksZ) {
		CompoundTag tag = source.copy();
		int shiftX = offsetChunksX * SECTION_BLOCKS;
		int shiftZ = offsetChunksZ * SECTION_BLOCKS;
		CompoundTag sections = tag.getCompoundOrEmpty("Sections");
		for (String key : List.copyOf(sections.keySet())) {
			CompoundTag records = sections.getCompoundOrEmpty(key);
			for (Tag element : records.getListOrEmpty("Records")) {
				if (element instanceof CompoundTag record) {
					shiftPosition(record, shiftX, shiftZ);
				}
			}
		}
		return tag;
	}

	static int lowestSectionY(CompoundTag chunk) {
		int lowest = Integer.MAX_VALUE;
		for (Tag element : chunk.getListOrEmpty("sections")) {
			if (element instanceof CompoundTag section && section.contains("Y")) {
				lowest = Math.min(lowest, section.getByteOr("Y", (byte) 0));
			}
		}
		return lowest == Integer.MAX_VALUE ? 0 : lowest;
	}

	/**
	 * Highest section that still holds a non-air block. Reported as a section index on purpose: decoding
	 * the packed palette indices would cost a full block scan, and the conservative {@code Y * 16 + 15}
	 * bound is enough for the dimension height check.
	 */
	static int highestContentSectionY(CompoundTag chunk) {
		int highest = Integer.MIN_VALUE;
		for (Tag element : chunk.getListOrEmpty("sections")) {
			if (!(element instanceof CompoundTag section)) {
				continue;
			}
			int y = section.getByteOr("Y", (byte) 0);
			if (hasContent(section) && y > highest) {
				highest = y;
			}
		}
		return highest == Integer.MIN_VALUE ? lowestSectionY(chunk) : highest;
	}

	private static boolean hasContent(CompoundTag section) {
		for (Tag entry : section.getCompoundOrEmpty("block_states").getListOrEmpty("palette")) {
			if (entry instanceof CompoundTag state) {
				// 26.3 stores a palette entry as {id, properties}; before the data fixer runs it is still
				// {Name, Properties}, so both spellings have to be accepted here.
				String name = state.getStringOr("id", state.getStringOr("Name", ""));
				if (!name.isEmpty() && !AIR_NAMES.contains(name)) {
					return true;
				}
			} else if (entry != null) {
				return true;
			}
		}
		return false;
	}

	private static void shiftPositions(CompoundTag owner, String listKey, int shiftX, int shiftZ) {
		for (Tag element : owner.getListOrEmpty(listKey)) {
			if (element instanceof CompoundTag entry) {
				shiftPosition(entry, shiftX, shiftZ);
			}
		}
	}

	private static void shiftPosition(CompoundTag holder, int shiftX, int shiftZ) {
		int[] pos = holder.getIntArray("pos").orElse(null);
		if (pos == null || pos.length != 3) {
			return;
		}
		pos[0] += shiftX;
		pos[2] += shiftZ;
		holder.putIntArray("pos", pos);
	}
}
