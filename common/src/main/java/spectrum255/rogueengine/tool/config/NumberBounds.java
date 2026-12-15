package spectrum255.rogueengine.tool.config;

/** Inclusive numeric bounds shown in the range tooltip and enforced before the model is touched. */
public record NumberBounds(double min, double max, boolean unbounded) {
	public static final NumberBounds UNBOUNDED = new NumberBounds(0.0D, 0.0D, true);

	public static NumberBounds of(double min, double max) {
		return new NumberBounds(min, max, false);
	}

	/** A floor with no ceiling, which is what the model itself states for ore depths and warning blocks. */
	public static NumberBounds minOnly(double min) {
		return new NumberBounds(min, Double.POSITIVE_INFINITY, false);
	}

	public boolean contains(double value) {
		return unbounded || (value >= min && value <= max);
	}

	public boolean maxIsUnbounded() {
		return unbounded || Double.isInfinite(max);
	}

	/** Whole numbers get integer arguments so the message reads "between 1 and 64", not "1.0". */
	public Object minArgument() {
		// Spelled as statements on purpose: a conditional with Double and Long operands undergoes binary
		// numeric promotion, which would unbox both branches to double and box the result back as Double.
		if (unbounded || min != Math.rint(min)) {
			return Double.valueOf(min);
		}
		return Long.valueOf((long) min);
	}

	public Object maxArgument() {
		if (unbounded || max != Math.rint(max)) {
			return Double.valueOf(max);
		}
		return Long.valueOf((long) max);
	}
}
