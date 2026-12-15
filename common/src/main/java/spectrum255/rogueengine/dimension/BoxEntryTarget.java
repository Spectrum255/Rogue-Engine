package spectrum255.rogueengine.dimension;

import java.util.Optional;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

import spectrum255.rogueengine.instance.BoxDefinition;
import spectrum255.rogueengine.map.SpawnSafety;
import spectrum255.rogueengine.profile.BoxProfile;

/**
 * The block a box hands a player to.
 *
 * <p>A fixed profile spawn carries decimals, and the level's respawn point and the entry teleport have to agree on
 * which block that is. The {@code SpawnSafety} gates used to certify the scene's own spawn point instead, so a box
 * whose profile entry differed from it passed creation and dropped the player into terrain - and one block of
 * disagreement between the two readers is enough for that, because the gate reads one cell and the player stands
 * in another.
 */
public final class BoxEntryTarget {
	private BoxEntryTarget() {
	}

	/** The declared entry block, or empty for a search profile, whose preparation picks a safe spot itself. */
	public static Optional<BlockPos> fixed(BoxProfile profile) {
		return profile.spawn() instanceof BoxProfile.FixedSpawn spawn ? Optional.of(block(spawn)) : Optional.empty();
	}

	public static BlockPos block(BoxProfile.FixedSpawn spawn) {
		return new BlockPos((int) Math.floor(spawn.x()), (int) Math.floor(spawn.y()), (int) Math.floor(spawn.z()));
	}

	/**
	 * What is wrong with standing at this box's entry block, or null when a player fits there.
	 *
	 * <p>An entry the placement never had to touch is left to the preparation that precedes the teleport:
	 * {@link SpawnSafety#unsafeReason} reads three blocks through {@code Level#getBlockState}, which generates a
	 * chunk the server does not hold, and these gates run on the server thread while a box is being created or
	 * reset. A profile that points outside the terrain this box already owns therefore stays uncertified here
	 * rather than stalling the tick to certify it.
	 */
	public static String unsafeEntryReason(ServerLevel level, BoxDefinition definition) {
		Optional<BoxProfile> profile = definition.tryProfile(level.registryAccess());
		if (profile.isEmpty()) {
			return null;
		}
		Optional<BlockPos> entry = fixed(profile.get());
		if (entry.isEmpty() || !level.isLoaded(entry.get())) {
			return null;
		}
		return SpawnSafety.unsafeReason(level, entry.get());
	}
}
