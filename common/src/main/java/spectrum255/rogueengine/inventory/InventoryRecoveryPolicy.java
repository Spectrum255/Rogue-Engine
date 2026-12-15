package spectrum255.rogueengine.inventory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.dimension.FamilyKeys;

public final class InventoryRecoveryPolicy {
	private InventoryRecoveryPolicy() {
	}

	/**
	 * Whether the dimension the player occupies is still the box the record was opened for.
	 *
	 * <p>Compared by family, not by the key the record names: a box's own nether is part of the box, so a player
	 * who stands there has not left and their body is not the outside inventory. Judging this on the body key alone
	 * resolved an interrupted leave as "the player is out" the moment families were reachable, which handed the
	 * external snapshot to a body still wearing the box's gear.</p>
	 */
	public static boolean isInsideBox(PlayerInventoryRecord record, ResourceKey<Level> current) {
		return current != null && FamilyKeys.instanceOf(current).filter(record.instanceId()::equals).isPresent();
	}

	/**
	 * Leaves must settle before enters: a box to box move keeps an EXITING record for the old box next to an
	 * ENTERING record for the new one, and merging the old box back in after the new session started would
	 * double its contents.
	 */
	public static List<PlayerInventoryRecord> recoveryOrder(Collection<PlayerInventoryRecord> records) {
		List<PlayerInventoryRecord> ordered = new ArrayList<>(records);
		ordered.sort(Comparator.comparingInt(record -> switch (record.phase()) {
			case EXITING -> 0;
			case ENTERING -> 1;
			case INSIDE -> 2;
			case IDLE -> 3;
			}));
		return List.copyOf(ordered);
	}

	/**
	 * The transactions that were opened but never reached a stable phase. A new transition must not start on top
	 * of one of these, because the record of the interrupted phase is the only place the unapplied half of the
	 * inventory lives.
	 */
	public static List<PlayerInventoryRecord> staleTransactions(Collection<PlayerInventoryRecord> records) {
		List<PlayerInventoryRecord> stale = new ArrayList<>();
		for (PlayerInventoryRecord record : recoveryOrder(records)) {
			if (record.isPending()) {
				stale.add(record);
			}
		}
		return List.copyOf(stale);
	}

	/**
	 * The box sessions that claim the player is inside a box while they are standing somewhere else. One of these
	 * can be closed safely: the body the player arrived with is what they carried out. Two of them cannot be
	 * ordered by reasoning, because closing the first hands back that box's outside baseline, and capturing the
	 * body a second later would store <em>those</em> items as the second box's contents - destroying them.
	 *
	 * <p>So the caller gets every candidate and decides for itself: exactly one is a recovery, more than one is a
	 * report the operator has to read.</p>
	 */
	public static List<PlayerInventoryRecord> orphanedSessions(Collection<PlayerInventoryRecord> records,
			ResourceKey<Level> current) {
		List<PlayerInventoryRecord> stranded = new ArrayList<>();
		for (PlayerInventoryRecord record : recoveryOrder(records)) {
			if (record.phase() == PlayerInventoryRecord.Phase.INSIDE && record.destination() != null
					&& !record.destination().equals(current)) {
				stranded.add(record);
			}
		}
		return List.copyOf(stranded);
	}

	/**
	 * @param carriedByAnotherBox the player is standing in some <em>other</em> box, so their body belongs to that
	 *        box's session rather than to the outside world. Discarding this record then must not write an external
	 *        baseline over it: on a refused box&nbsp;A&nbsp;&rarr;&nbsp;box&nbsp;B move, A's record stays INSIDE and
	 *        the copy of A's contents it holds is the only one left, while B's {@code outside} half is A's outside
	 *        baseline - applied to a body still wearing A, it would leave A's items behind in the record and hand
	 *        the player their pre-box inventory to lose on the next leave.
	 * @param hasOutside whether the record parked an external inventory on the way in. {@code bring_on_enter} leaves
	 *        that half empty because it takes nothing off the player, and an empty snapshot is not a state to
	 *        restore: applying one wipes items, equipment and the ender chest off a body still wearing its own.
	 */
	public static Outcome recover(PlayerInventoryRecord.Phase phase, boolean transitionApplied, boolean insideBox,
			boolean carriedByAnotherBox, boolean hasOutside) {
		return switch (phase) {
			case IDLE -> new Outcome(Action.NONE, PlayerInventoryRecord.Phase.IDLE);
			case INSIDE -> new Outcome(Action.NONE, PlayerInventoryRecord.Phase.INSIDE);
			case ENTERING -> insideBox
					? new Outcome(transitionApplied ? Action.NONE : Action.APPLY_INSIDE, PlayerInventoryRecord.Phase.INSIDE)
					: new Outcome(carriedByAnotherBox || !hasOutside ? Action.NONE : Action.APPLY_OUTSIDE,
							PlayerInventoryRecord.Phase.IDLE);
			case EXITING -> insideBox
					? new Outcome(transitionApplied ? Action.APPLY_INSIDE : Action.NONE, PlayerInventoryRecord.Phase.INSIDE)
					: new Outcome(transitionApplied ? Action.NONE : Action.APPLY_LEAVE_COMPLETION,
							PlayerInventoryRecord.Phase.IDLE);
		};
	}

	public record Outcome(Action action, PlayerInventoryRecord.Phase phase) {
		public Outcome {
			if (action == null || phase == null) {
				throw new IllegalArgumentException("Recovery outcome is incomplete");
			}
		}
	}

	public enum Action {
		NONE,
		APPLY_OUTSIDE,
		APPLY_INSIDE,
		APPLY_LEAVE_COMPLETION
	}
}
