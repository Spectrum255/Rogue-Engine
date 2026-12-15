package spectrum255.rogueengine.instance;

public enum BoxState {
	CREATING,
	ACTIVE,
	RESETTING,
	ARCHIVING,
	ARCHIVED,
	RESTORING,
	DESTROY_PENDING,
	DESTROYED,
	RECOVERY_REQUIRED;

	/**
	 * True for the states whose contract is "no dimension is open": the box is retired, so a missing level is the
	 * expected shape rather than an outage. Recovery paths keyed on {@code ACTIVE} alone get this wrong, and the
	 * cost of getting it wrong is a live dimension attached to a box that every other service treats as gone.
	 */
	public boolean keepsDimensionClosed() {
		return this == ARCHIVED || this == DESTROY_PENDING || this == DESTROYED;
	}

	public boolean canTransitionTo(BoxState target) {
		if (target == null || target == this) {
			return false;
		}
		return switch (this) {
			case CREATING -> target == ACTIVE || target == RECOVERY_REQUIRED;
			case ACTIVE -> target == ARCHIVING || target == RESETTING || target == RECOVERY_REQUIRED;
			case RESETTING -> target == ACTIVE || target == RECOVERY_REQUIRED;
			case ARCHIVING -> target == ARCHIVED || target == RECOVERY_REQUIRED;
			case ARCHIVED -> target == RESTORING || target == DESTROY_PENDING || target == RECOVERY_REQUIRED;
			case RESTORING -> target == ACTIVE || target == RECOVERY_REQUIRED;
			case DESTROY_PENDING -> target == DESTROYED || target == RECOVERY_REQUIRED;
			// Retirement is the only exit a box awaiting recovery gets: archiving unloads the dimension and
			// leaves the files for inspection, and without it a failed operation stranded the box forever,
			// unable to be archived or destroyed by any command.
			case RECOVERY_REQUIRED -> target == ARCHIVING;
			case DESTROYED -> false;
		};
	}
}
