package spectrum255.rogueengine.codec;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.ToDoubleFunction;
import java.util.function.ToIntFunction;

/**
 * A window declared once, with the only way to read the field it governs.
 *
 * <p>The island settings used to state their ranges in three places: {@code Codec.intRange} per field, an
 * {@code ||} chain in {@code validate()}, and a table in the configuration screen. The chain was the one that named
 * nothing, and the screen's copy was free to disagree - which it did, holding {@code center_y} to the overworld's
 * ceiling long after a taller dimension type became legal. A window that carries its own accessor cannot be paired
 * with the wrong field or edited in one copy only, and the screen can be built from it.</p>
 */
public final class Bounds {
	private Bounds() {
	}

	public record IntBound<T>(String key, int min, int max, ToIntFunction<T> value) {
		public Optional<String> refusal(T owner) {
			return RangeChecks.refusal(key, value.applyAsInt(owner), min, max);
		}
	}

	public record DecimalBound<T>(String key, double min, double max, ToDoubleFunction<T> value) {
		public Optional<String> refusal(T owner) {
			return RangeChecks.refusal(key, value.applyAsDouble(owner), min, max);
		}
	}

	/** The message for every window the owner stepped outside, in declaration order. */
	public static <T> List<Optional<String>> refusals(T owner, List<IntBound<T>> integers,
			List<DecimalBound<T>> decimals) {
		List<Optional<String>> refusals = new ArrayList<>();
		integers.forEach(bound -> refusals.add(bound.refusal(owner)));
		decimals.forEach(bound -> refusals.add(bound.refusal(owner)));
		return refusals;
	}

	/** One line for every window the owner stepped outside, so a refused document is fixable in one pass. */
	public static <T> Optional<String> joined(String subject, T owner, List<IntBound<T>> integers,
			List<DecimalBound<T>> decimals) {
		return RangeChecks.joined(subject, refusals(owner, integers, decimals));
	}
}
