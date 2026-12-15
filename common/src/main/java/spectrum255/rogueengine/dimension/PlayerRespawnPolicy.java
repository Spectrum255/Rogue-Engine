package spectrum255.rogueengine.dimension;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

public final class PlayerRespawnPolicy {
	/** What a finished move does to one of the player's unfinished hand-back records. */
	public enum Settlement {
		/** The player is back in shared space, so the respawn point the box was holding goes onto them again. */
		HAND_BACK,
		/** The player moved on into another box, which already carried that respawn point into its own record. */
		RETIRE
	}

	private PlayerRespawnPolicy() {
	}

	/**
	 * Which records the move that ended in {@code entered} settles. The record of the box the player is standing in
	 * is the session still open and stays; stepping out of it into shared space hands that one back, and moving on
	 * into another box retires the rest. Two records with no box to enter is a state this refuses to guess about:
	 * the later hand-back would overwrite a bed with the wrong box's, so none is settled and the caller reports it.
	 */
	public static Map<UUID, Settlement> settlements(Collection<UUID> open, UUID entered) {
		List<UUID> others = open.stream().filter(instanceId -> !instanceId.equals(entered)).toList();
		if (entered == null && others.size() > 1) {
			return Map.of();
		}
		Settlement settlement = entered == null ? Settlement.HAND_BACK : Settlement.RETIRE;
		Map<UUID, Settlement> settlements = new HashMap<>();
		for (UUID instanceId : others) {
			settlements.put(instanceId, settlement);
		}
		return Map.copyOf(settlements);
	}

	public static boolean isExternalCandidate(ResourceKey<Level> dimension) {
		return dimension != null && DimensionSeeds.seedFor(dimension).isEmpty();
	}

	/**
	 * Whether a death inside a box has to be answered by this mod rather than by vanilla's own respawn point.
	 *
	 * <p>{@code respawnStaysInside} is the family answer: a bed anywhere in the box the player died in - the body or
	 * one of its satellites - still belongs to the box, so vanilla may keep it. Before families existed the
	 * comparison was simply {@code respawnDimension == currentDimension}, which ejected a player who died in a
	 * satellite even though their bed was two doors away.</p>
	 */
	public static boolean shouldUseFallback(ResourceKey<Level> currentDimension, boolean independentRespawn,
			ResourceKey<Level> respawnDimension, Predicate<ResourceKey<Level>> respawnStaysInside) {
		if (DimensionSeeds.seedFor(currentDimension).isEmpty()) {
			return false;
		}
		if (respawnDimension != null && respawnStaysInside.test(respawnDimension)) {
			return false;
		}
		return !independentRespawn || respawnDimension == null || !respawnDimension.equals(currentDimension);
	}
}
