package spectrum255.rogueengine.inventory;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Which online playerdata files an inventory settlement actually has to force to disk. Vanilla only flushes player
 * data on its own clock, so after {@link PlayerInventoryService} rewrote a body it must persist the change itself -
 * but only for the players whose bodies it touched and who are still connected. An offline player has no in-memory
 * body to lose; their record on disk already describes the transaction and the next join settles from it, so
 * waiting for them would only add work the disconnect already made moot.
 *
 * <p>Deciding on a {@link Predicate} rather than a live {@code PlayerList} keeps this a pure function: the flush
 * set is verifiable without a server, and it is idempotent for a fixed input so a tick that settles twice flushes the
 * same players rather than drifting.</p>
 */
public final class BodyFlushPolicy {
	private BodyFlushPolicy() {
	}

	/**
	 * The subset of {@code pendingBodyWrites} that is still online, in encounter order. Nothing outside the pending
	 * set is ever selected, so an untouched player is never dragged into the flush.
	 */
	public static Set<UUID> select(Collection<UUID> pendingBodyWrites, Predicate<UUID> isOnline) {
		Set<UUID> toFlush = new LinkedHashSet<>();
		for (UUID playerId : pendingBodyWrites) {
			if (isOnline.test(playerId)) {
				toFlush.add(playerId);
			}
		}
		return toFlush;
	}
}
