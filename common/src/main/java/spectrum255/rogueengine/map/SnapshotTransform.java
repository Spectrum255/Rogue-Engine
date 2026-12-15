package spectrum255.rogueengine.map;

import java.util.List;
import java.util.Objects;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.DirectionalBlock;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

public final class SnapshotTransform {
	private SnapshotTransform() {
	}

	public static BlockPos transformPos(BlockPos local, Rotation rotation, Mirror mirror, BlockPos anchor) {
		return StructureTemplate.transform(local, mirror, rotation, BlockPos.ZERO).offset(anchor);
	}

	public static BoundingBox bounds(MapSnapshot snapshot, Rotation rotation, Mirror mirror, BlockPos anchor) {
		Objects.requireNonNull(snapshot, "snapshot");
		BoundingBox local = snapshot.localBounds();
		BoundingBox result = null;
		for (BlockPos corner : List.of(new BlockPos(local.minX(), local.minY(), local.minZ()),
				new BlockPos(local.maxX(), local.maxY(), local.maxZ()),
				new BlockPos(local.minX(), local.maxY(), local.minZ()),
				new BlockPos(local.maxX(), local.minY(), local.maxZ()),
				new BlockPos(local.minX(), local.minY(), local.maxZ()),
				new BlockPos(local.maxX(), local.maxY(), local.minZ()),
				new BlockPos(local.minX(), local.maxY(), local.maxZ()),
				new BlockPos(local.maxX(), local.minY(), local.minZ()))) {
			BlockPos world = transformPos(corner, rotation, mirror, anchor);
			BoundingBox point = new BoundingBox(world);
			result = result == null ? point : result.encapsulate(point);
		}
		return result;
	}

	/**
	 * Which properties carry orientation is the block's business, so this delegates. Naming
	 * {@link DirectionalBlock#FACING} here left every other rotated scene content pointing where the source scene
	 * put it: log {@code axis}, wall connections, stair {@code shape}, bed parts and door hinges all survived a
	 * quarter turn unchanged. Mirror-then-rotate matches {@link #transformPos} above and vanilla's own placement.
	 */
	public static BlockState transformState(BlockState state, Rotation rotation, Mirror mirror) {
		return state.mirror(mirror).rotate(rotation);
	}
}
