package spectrum255.rogueengine.map;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Whether a box may hand a player to a scene spawn point: something solid under the feet, nothing solid in the
 * feet or head block, and no fluid at the feet. Creation and reset both gate on it, and both refuse the box
 * rather than drop the player into terrain.
 *
 * <p>{@link #unsafeReason} exists because the boolean alone cost an acceptance afternoon. Every caller threw the
 * same bare "spawn is not safe", and the ways to reach it - the scene never covered the layer underfoot, terrain
 * generated into the head block, lava where the player was supposed to stand - name three different files to fix.
 * The reason is the same judgement, written out.
 *
 * <p>The reader type is the narrowest one the judgement can act on: it samples three block states and asks each for
 * its collision shape, which in this version takes a {@link BlockGetter}. That is what makes the judgement testable
 * against a hand-written reader, and every production caller already holds a {@code ServerLevel}.
 */
public final class SpawnSafety {
	private SpawnSafety() {
	}

	public static boolean isSafe(BlockGetter level, BlockPos pos) {
		return unsafeReason(level, pos) == null;
	}

	/** What is wrong with standing at {@code pos}, or null when a player fits there. */
	public static String unsafeReason(BlockGetter level, BlockPos pos) {
		BlockState ground = level.getBlockState(pos.below());
		BlockState feet = level.getBlockState(pos);
		BlockState head = level.getBlockState(pos.above());
		List<String> problems = new ArrayList<>();
		if (ground.getCollisionShape(level, pos.below()).isEmpty()) {
			problems.add("underfoot is " + describe(ground));
		}
		if (!feet.getCollisionShape(level, pos).isEmpty()) {
			problems.add("feet are " + describe(feet));
		}
		if (!head.getCollisionShape(level, pos.above()).isEmpty()) {
			problems.add("head is " + describe(head));
		}
		if (feet.is(Blocks.WATER)) {
			problems.add("feet are in water");
		}
		if (feet.is(Blocks.LAVA)) {
			problems.add("feet are in lava");
		}
		return problems.isEmpty() ? null : pos.toShortString() + ": " + String.join(", ", problems);
	}

	private static String describe(BlockState state) {
		return BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
	}
}
