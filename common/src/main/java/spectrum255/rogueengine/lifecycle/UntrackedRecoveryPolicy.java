package spectrum255.rogueengine.lifecycle;

import spectrum255.rogueengine.instance.BoxState;

/**
 * What to do with a box that sits in a transient state the write-ahead log no longer mentions.
 *
 * <p>{@code InstanceJournal.commit} checkpoints the log, and an operation commits its transient state <em>before</em>
 * the work that leaves it behind: a reset flips to RESETTING and only then clears and places the scene. A process
 * that died inside that window is therefore invisible to the record-driven recovery pass, which is the only pass the
 * boot path otherwise has. This policy names the states that still have a driver worth running.</p>
 *
 * <p>ARCHIVING and RESTORING are deliberately absent. Their finisher is the dimension restore itself, and a box the
 * restore refused to load has to stay in its transient state so the next start can retry it - promoting it to
 * RECOVERY_REQUIRED would retire a box that is merely waiting for data.</p>
 */
public final class UntrackedRecoveryPolicy {
	public enum Action {
		/** Re-run the interrupted reset from the top; the clearing and the placement are both idempotent. */
		REDRIVE_RESET,
		/** Nothing can be finished without the operation record, so hand the box to the operator. */
		REQUIRE_RECOVERY,
		NONE
	}

	private UntrackedRecoveryPolicy() {
	}

	public static Action actionFor(BoxState state) {
		return switch (state) {
			case RESETTING -> Action.REDRIVE_RESET;
			case CREATING, DESTROY_PENDING -> Action.REQUIRE_RECOVERY;
			default -> Action.NONE;
		};
	}
}
