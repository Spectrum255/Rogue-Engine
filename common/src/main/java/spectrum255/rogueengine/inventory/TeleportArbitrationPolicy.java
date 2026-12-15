package spectrum255.rogueengine.inventory;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/**
 * Decides what an intercepted {@link net.minecraft.server.level.ServerPlayer#teleport} call means for the box
 * inventory transaction of that player. Datapacks and other mods can teleport players at any moment, so a move
 * that is not the one we opened a transaction for has to be told apart from the one that is: an unrelated move that
 * takes the player away from the box closes the transaction, while one that leaves them owing the same box - or
 * moving between a box's own dimensions - must not be booked as a legal leave. A queued box teleport must also
 * never pull the player back afterwards.
 */
public final class TeleportArbitrationPolicy {
	private TeleportArbitrationPolicy() {
	}

	/**
	 * @param awaited the dimension the open transaction was waiting for the player in, or {@code null} when none is
	 * @param sameNamespace both ends of the move are the same inventory namespace, so the player's body never
	 *        changed hands. This covers a box's own dimensions, a move that does not move at all, and - deliberately
	 *        - shared space to shared space: the real overworld and the real nether are one namespace, and a session
	 *        our own portal opened is still owed to the box the player walked out of there.
	 */
	public static Decision evaluate(ResourceKey<Level> target, ResourceKey<Level> awaited, boolean sameNamespace) {
		if (target.equals(awaited)) {
			return Decision.PROCEED;
		}
		// A move inside one namespace is not the leave the open session describes. Settling it as one is what let an
		// unrelated teleport of another mod hand a box's items back while the player was still inside the box, and a
		// same dimension move - which is what a datapack running {@code /tp} at a player does most often - must not
		// cancel a box arrival that is still waiting on chunks either. {@code settle} after the arrival covers the
		// session either way, against the dimension the player actually ended up in.
		if (sameNamespace) {
			return Decision.IGNORE;
		}
		return Decision.SUPERSEDE;
	}

	/**
	 * A finished teleport only retires the awaited dimension when the player really arrived there. Any other move
	 * leaves the open transaction alone, so a teleport nested inside the vanilla transition cannot retire the
	 * intent we are still waiting for.
	 */
	public static boolean fulfillsTransaction(ResourceKey<Level> awaited, ResourceKey<Level> landed) {
		return awaited != null && awaited.equals(landed);
	}

	public enum Decision {
		/** This teleport is the one our open transaction was waiting for. */
		PROCEED,
		/** Neither ours, nor an end to ours: the transaction that is open keeps waiting for the move it asked for. */
		IGNORE,
		/** Another teleport won: settle the old transaction and open one for this move. */
		SUPERSEDE
	}
}
