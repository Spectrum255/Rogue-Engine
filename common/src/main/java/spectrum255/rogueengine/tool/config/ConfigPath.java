package spectrum255.rogueengine.tool.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Where a node sits inside a configuration tree, for example template.presets[].name. List elements
 * carry the literal [] segment instead of an index: every element of a list shares one path, which is
 * what lets the schema be compared against the codec path set without inventing fake indices.
 */
public record ConfigPath(List<String> segments) {
	public static final String LIST_SEGMENT = "[]";
	public static final String MAP_SEGMENT = "{}";

	public ConfigPath {
		segments = List.copyOf(segments);
	}

	public static ConfigPath root() {
		return new ConfigPath(List.of());
	}

	public static ConfigPath of(String... segments) {
		return new ConfigPath(List.of(segments));
	}

	public ConfigPath child(String key) {
		Objects.requireNonNull(key, "key");
		if (key.isEmpty()) {
			return this;
		}
		List<String> extended = new ArrayList<>(segments);
		extended.add(key);
		return new ConfigPath(extended);
	}

	public ConfigPath listElement() {
		return child(LIST_SEGMENT);
	}

	public ConfigPath mapValue() {
		return child(MAP_SEGMENT);
	}

	public boolean isRoot() {
		return segments.isEmpty();
	}

	/** Root through parent. Used to expand every ancestor of a leaf that failed validation. */
	public List<ConfigPath> ancestors() {
		List<ConfigPath> result = new ArrayList<>();
		for (int end = 1; end < segments.size(); end++) {
			result.add(new ConfigPath(segments.subList(0, end)));
		}
		return List.copyOf(result);
	}

	@Override
	public String toString() {
		// A bracketed segment hugs the name before it: template.presets[], not template.presets.[] - the drift
		// report and the audit diff both print these, and a stray dot reads as a different path.
		StringBuilder text = new StringBuilder();
		for (String segment : segments) {
			boolean bracket = segment.equals(LIST_SEGMENT) || segment.equals(MAP_SEGMENT);
			if (!bracket && text.length() > 0) {
				text.append('.');
			}
			text.append(segment);
		}
		return text.toString();
	}
}
