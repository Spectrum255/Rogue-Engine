package spectrum255.rogueengine.tool.config;

import java.util.ArrayList;
import java.util.List;

/**
 * Decides whether a rendered layout is actually visible, using nothing but integers. It lives here
 * rather than in the client source set because both the screen's own {@code too_small} notice and
 * the real-client audit have to agree on what "broken" means - and the test source set cannot see
 * {@code common/src/client}.
 *
 * <p>Findings carry a message key plus its arguments, never a sentence, so the audit report is
 * translatable and can be diffed across runs.</p>
 */
public final class LayoutAudit {
	/** Below this the tree cannot show one heading plus one field, so the screen says so instead of clipping. */
	public static final int MINIMUM_CONTENT_HEIGHT = 48;

	private static final String OUT_OF_BOUNDS = "rogueengine.config.audit.out_of_bounds";
	private static final String OVERLAP = "rogueengine.config.audit.overlap";
	private static final String TOO_SMALL = "rogueengine.config.too_small";

	private LayoutAudit() {
	}

	/** One rendered element. The interval is half-open: {@code right} and {@code bottom} are exclusive. */
	public record Box(String id, int x, int y, int width, int height) {
		public int right() {
			return x + width;
		}

		public int bottom() {
			return y + height;
		}

		public boolean visible() {
			return width > 0 && height > 0;
		}

		/** A box with no size counts as outside: nothing was drawn, which is the failure we want named. */
		public boolean outside(int screenWidth, int screenHeight) {
			return !visible() || x < 0 || y < 0 || right() > screenWidth || bottom() > screenHeight;
		}

		public boolean overlaps(Box other) {
			return visible() && other.visible()
					&& x < other.right() && other.x < right()
					&& y < other.bottom() && other.y < bottom();
		}
	}

	/** A finding is a message key plus the arguments that fill its placeholders, never an English sentence. */
	public record Problem(String messageKey, List<Object> arguments) {
		public Problem {
			arguments = List.copyOf(arguments);
		}
	}

	public static boolean tooSmall(int contentHeight) {
		return contentHeight < MINIMUM_CONTENT_HEIGHT;
	}

	/**
	 * Everything wrong with one screen state. When the content area is below the floor the short
	 * circuit is deliberate: at that size every widget overflows, and a wall of findings would hide
	 * the single reason the screen cannot be shown.
	 */
	public static List<Problem> audit(List<Box> boxes, int screenWidth, int screenHeight, int contentHeight) {
		if (tooSmall(contentHeight)) {
			return List.of(new Problem(TOO_SMALL, List.of()));
		}
		List<Problem> problems = new ArrayList<>(outOfBounds(boxes, screenWidth, screenHeight));
		problems.addAll(collisions(boxes));
		return List.copyOf(problems);
	}

	public static List<Problem> outOfBounds(List<Box> boxes, int screenWidth, int screenHeight) {
		List<Problem> problems = new ArrayList<>();
		for (Box box : boxes) {
			if (box.outside(screenWidth, screenHeight)) {
				problems.add(new Problem(OUT_OF_BOUNDS,
						List.of(box.id(), box.x(), box.y(), box.width(), box.height(), screenWidth, screenHeight)));
			}
		}
		return List.copyOf(problems);
	}

	/** Pairs only, reported once per pair: naming (a, b) and (b, a) would double every overlap line in the audit. */
	public static List<Problem> collisions(List<Box> boxes) {
		List<Problem> problems = new ArrayList<>();
		for (int i = 0; i < boxes.size(); i++) {
			for (int j = i + 1; j < boxes.size(); j++) {
				Box a = boxes.get(i);
				Box b = boxes.get(j);
				if (a.overlaps(b)) {
					problems.add(new Problem(OVERLAP, List.of(a.id(), b.id())));
				}
			}
		}
		return List.copyOf(problems);
	}
}
