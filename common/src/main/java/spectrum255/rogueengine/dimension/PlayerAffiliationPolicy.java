package spectrum255.rogueengine.dimension;

import java.util.function.Predicate;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/**
 * What a finished dimension change does to the record of which box a player is out on behalf of.
 *
 * <p>The record may only exist while the player is standing in space the rest of the server shares. It is the sole
 * evidence that a portal in that space belongs to a box rather than to the world, because the dimension itself
 * cannot tell - a box and the vanilla overworld use the same nether. Every move that ends in a box, ends in the
 * fallback dimension or starts from it therefore retires the record, so one that survived a missed clear cannot
 * later grab an unrelated portal.
 */
public final class PlayerAffiliationPolicy {
	public enum Action {
		/** The player left a box into shared space, so the box has to be recorded. */
		SET,
		/** The player is back on the world's own account: whatever was recorded before is void. */
		CLEAR,
		/** Neither end of the move settles anything, so an earlier record still stands. */
		KEEP
	}

	private PlayerAffiliationPolicy() {
	}

	public static Action evaluate(ResourceKey<Level> source, ResourceKey<Level> target, ResourceKey<Level> fallback,
			Predicate<ResourceKey<Level>> isBoxDimension) {
		if (source.equals(target)) {
			return Action.KEEP;
		}
		// Level.OVERWORLD joins the configured fallback on purpose. A server may point the fallback somewhere else
		// while its players still walk into the vanilla nether from the vanilla overworld, and a portal used from
		// there is nobody's errand.
		if (isBoxDimension.test(target) || target.equals(fallback) || source.equals(fallback)
				|| source.equals(Level.OVERWORLD)) {
			return Action.CLEAR;
		}
		return isBoxDimension.test(source) ? Action.SET : Action.KEEP;
	}

	/**
	 * Whether a stored record may still stand for a player who is currently in {@code where}. Used when a player
	 * comes back online, because vanilla drops them wherever their own save said and no move was ever observed:
	 * a record that points at a box while the player is standing in a box or in shared home space is a leftover,
	 * and keeping it would let an unrelated portal answer to a box they departed long ago.
	 */
	public static boolean mayHoldRecord(ResourceKey<Level> where, ResourceKey<Level> fallback,
			Predicate<ResourceKey<Level>> isBoxDimension) {
		return !isBoxDimension.test(where) && !where.equals(fallback) && !where.equals(Level.OVERWORLD);
	}
}
