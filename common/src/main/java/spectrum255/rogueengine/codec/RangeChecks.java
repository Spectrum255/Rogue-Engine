package spectrum255.rogueengine.codec;

import java.util.List;
import java.util.Optional;

/**
 * Range checks that name the key they rejected.
 *
 * <p>{@code Codec.intRange} refuses with {@code Value 999 outside of range [1:64]}. That is the right answer for a
 * programmer reading a stack trace and the wrong one for the person who edited the file: a settings document has
 * eleven numbers in it and the message names none of them. The same reasoning is why these helpers exist rather than
 * a chain of {@code ||} in each record - a chain says "the document is invalid" and makes an author bisect their own
 * JSON to find the field.</p>
 *
 * <p>Every message here carries the key, the observed value, and the window, so one log line is enough to fix the
 * file. A refusal that lists several fields lists them all at once, because the second problem should not wait for
 * the first reload.</p>
 */
public final class RangeChecks {
	private RangeChecks() {
	}

	public static Optional<String> refusal(String key, long value, long min, long max) {
		return value < min || value > max ? Optional.of(outside(key, value, min, max)) : Optional.empty();
	}

	public static Optional<String> refusal(String key, double value, double min, double max) {
		if (!Double.isFinite(value)) {
			// NaN compares false against both ends of a window, so without this branch it would be reported as legal.
			return Optional.of('"' + key + "\": " + value + " is not a finite number");
		}
		return value < min || value > max ? Optional.of(outside(key, value, min, max)) : Optional.empty();
	}

	/** One line holding every refusal that spoke, or empty when the document is inside all of the windows. */
	public static Optional<String> joined(String subject, List<Optional<String>> refusals) {
		List<String> reasons = refusals.stream().flatMap(Optional::stream).toList();
		return reasons.isEmpty() ? Optional.empty() : Optional.of(subject + ": " + String.join(", ", reasons));
	}

	private static String outside(String key, Object value, Object min, Object max) {
		return '"' + key + "\": " + value + " must be between " + min + " and " + max;
	}
}
