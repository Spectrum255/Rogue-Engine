package spectrum255.rogueengine.inventory;

import spectrum255.rogueengine.profile.BoxProfile;

public final class InventoryTransferPolicy {
	private InventoryTransferPolicy() {
	}

	/**
	 * A box that shares the world's dimensions has no inventory namespace of its own, so it behaves as if both
	 * switches were spelled on: the player carries their own gear in and takes it out again. Anything a box from an
	 * older save really did park still gets handed back or merged on the way out, because suppressing that would
	 * strand the copy rather than isolate anything.
	 *
	 * @param keepsOwnCopy whether this box owns the half of the inventory that lives on its side of the door
	 */
	public static Plan enter(BoxProfile.InventoryPolicy policy, boolean hasStoredRecord, boolean keepsOwnCopy) {
		if (keepsOwnCopy && !policy.bringOnEnter()) {
			return new Plan(true, false, true, false, false, false);
		}
		return new Plan(false, false, false, hasStoredRecord, false, false);
	}

	public static Plan leave(BoxProfile.InventoryPolicy policy, boolean hasOutsideSnapshot, boolean keepsOwnCopy) {
		if (!keepsOwnCopy || policy.takeOnExit()) {
			return hasOutsideSnapshot
					? new Plan(false, true, false, true, false, false)
					: new Plan(false, false, false, false, false, false);
		}
		return new Plan(false, hasOutsideSnapshot, false, false, true, !hasOutsideSnapshot);
	}

	/**
	 * The plan for a box that no longer exists. Its half is void - the player can never walk back in - so the
	 * parked external inventory is handed back and nothing from the box is kept or merged. With no external
	 * snapshot the player brought their own items in ({@code bring_on_enter}), so the body is left untouched:
	 * a destroyed box must never confiscate property that was the player's to begin with. The profile is
	 * deliberately not consulted, because {@code take_on_exit} cannot be enforced by a box that is gone.
	 */
	public static Plan destroyedBox(boolean hasOutsideSnapshot) {
		return hasOutsideSnapshot
				? new Plan(false, true, false, false, false, false)
				: new Plan(false, false, false, false, false, false);
	}

	/**
	 * Which inventory a box session entered straight from another box has to save as its external half. The
	 * leaving box hands the real external items back during its own settlement, so storing what the player wears
	 * at that moment would park the previous box's contents in the new session and bury the external ones.
	 */
	public static OutsideBaseline outsideBaseline(Plan leavePlan) {
		if (leavePlan.restoreOutside()) {
			return OutsideBaseline.STORED;
		}
		return leavePlan.clearIfNoOutside() ? OutsideBaseline.EMPTY : OutsideBaseline.CURRENT;
	}

	public enum OutsideBaseline {
		/** The external snapshot the leaving box is about to restore. */
		STORED,
		/** The leaving box leaves the player empty handed. */
		EMPTY,
		/** Nothing is restored, so what the player carries is genuinely their outside inventory. */
		CURRENT
	}

	public record Plan(
			boolean saveOutside,
			boolean restoreOutside,
			boolean applyInside,
			boolean mergeInside,
			boolean saveInside,
			boolean clearIfNoOutside) {
	}
}
