package spectrum255.rogueengine.tool.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;

import spectrum255.rogueengine.tool.ConfigDraft;

/**
 * One declarative description of the whole draft. The tree the operator sees, the paths the drift test
 * compares against the codecs, and the expand-on-error logic are all read from this single structure,
 * so a field can no longer be added to the model and quietly left out of the screen.
 *
 * <p>Every node knows only its own {@link #key()}. Full paths are assembled by the renderer from the
 * ancestor chain, which is what lets list elements reuse one schema for all indices.
 */
public sealed interface ConfigNode permits ConfigNode.Group, ConfigNode.Choice, ConfigNode.ElementList,
		ConfigNode.KeyMap, ConfigNode.Leaf {

	String key();

	/** True for nodes that exist only for operator convenience and have no counterpart in the codecs. */
	default boolean synthetic() {
		return false;
	}

	/**
	 * An ordered container. {@code visibleWhen} false hides the subtree entirely; a non-null {@code present}
	 * turns the group into an optional block with an enable row, and {@code onDisable} is what drops the whole
	 * subtree. {@code present} stays null for every container that has no presence to switch, which is what
	 * keeps {@link #isOptional(ConfigDraft)} from offering to delete the identity group. {@code required} is the
	 * case where the model itself insists the block exists (a central_island template must carry a void
	 * boundary), so the toggle is not offered at all instead of being offered and refused.
	 */
	record Group(String key, List<ConfigNode> children, Predicate<ConfigDraft> visibleWhen,
			Predicate<ConfigDraft> present, Predicate<ConfigDraft> required,
			Function<ConfigDraft, ConfigDraft> onEnable, Function<ConfigDraft, ConfigDraft> onDisable,
			boolean synthetic) implements ConfigNode {
		public Group {
			children = List.copyOf(children);
		}

		public static Group plain(String key, List<ConfigNode> children) {
			return new Group(key, children, draft -> true, null, draft -> false, draft -> draft, draft -> draft,
					false);
		}

		public static Group conditional(String key, Predicate<ConfigDraft> visibleWhen, List<ConfigNode> children) {
			return new Group(key, children, visibleWhen, null, draft -> false, draft -> draft, draft -> draft, false);
		}

		public static Group optional(String key, Predicate<ConfigDraft> present,
				Function<ConfigDraft, ConfigDraft> onEnable, Function<ConfigDraft, ConfigDraft> onDisable,
				List<ConfigNode> children) {
			return optional(key, draft -> true, present, draft -> false, onEnable, onDisable, children);
		}

		public static Group optional(String key, Predicate<ConfigDraft> visibleWhen, Predicate<ConfigDraft> present,
				Predicate<ConfigDraft> required, Function<ConfigDraft, ConfigDraft> onEnable,
				Function<ConfigDraft, ConfigDraft> onDisable, List<ConfigNode> children) {
			return new Group(key, children, visibleWhen, present, required, onEnable, onDisable, false);
		}

		public static Group synthetic(String key, List<ConfigNode> children) {
			return new Group(key, children, draft -> true, null, draft -> false, draft -> draft, draft -> draft, true);
		}

		/** True when the renderer should draw the enable row for this draft. */
		public boolean isOptional(ConfigDraft draft) {
			return present != null && !required.test(draft);
		}

		public boolean isSyntheticBlock(ConfigDraft draft) {
			return present != null && required.test(draft);
		}
	}

	/**
	 * A sealed union. {@code key} is the container the codec writes (profile.spawn), {@code discriminatorKey}
	 * is the field inside that container the codecs read (spawn.mode), so the paths this node claims are the
	 * container plus the discriminator plus the active variant's children - exactly what the codec emits.
	 */
	record Choice(String key, String discriminatorKey, Function<ConfigDraft, String> discriminator,
			Map<String, List<ConfigNode>> variants,
			BiFunction<ConfigDraft, String, ConfigDraft> select) implements ConfigNode {
		public Choice {
			Map<String, List<ConfigNode>> copied = new LinkedHashMap<>();
			variants.forEach((name, nodes) -> copied.put(name, List.copyOf(nodes)));
			variants = Map.copyOf(copied);
		}

		public static Choice of(String key, String discriminatorKey, Function<ConfigDraft, String> discriminator,
					Map<String, List<ConfigNode>> variants, BiFunction<ConfigDraft, String, ConfigDraft> select) {
			return new Choice(key, discriminatorKey, discriminator, variants, select);
		}

		public List<String> variantKeys() {
			return List.copyOf(variants.keySet());
		}

		public List<ConfigNode> nodesFor(String variant) {
			return variants.getOrDefault(variant, List.of());
		}
	}

	/**
	 * A variable length list. {@code element(int)} builds the child nodes for one index with the index
	 * already captured in their closures, so reading and writing never need a locator argument.
	 * {@code visibleWhen} hides the whole list, which is how template.presets stays away from the kinds
	 * that may not have presets.
	 */
	record ElementList(String key, Predicate<ConfigDraft> visibleWhen, Function<ConfigDraft, Integer> size,
			IntFunction<List<ConfigNode>> element, Function<ConfigDraft, ConfigDraft> append,
			BiFunction<ConfigDraft, Integer, ConfigDraft> removeAt) implements ConfigNode {
		public static ElementList of(String key, Function<ConfigDraft, Integer> size,
					IntFunction<List<ConfigNode>> element, Function<ConfigDraft, ConfigDraft> append,
					BiFunction<ConfigDraft, Integer, ConfigDraft> removeAt) {
			return new ElementList(key, draft -> true, size, element, append, removeAt);
		}
	}

	/** String to double map, rewritten as a whole table instead of per row edits. */
	record KeyMap(String key, Function<ConfigDraft, Map<String, Double>> read,
			BiFunction<ConfigDraft, Map<String, Double>, ConfigDraft> write) implements ConfigNode {
	}

	/**
	 * A single editable value. {@code write} receives text that {@link FieldText} already accepted and may
	 * still throw when the model itself refuses a value (an unknown identifier, a blank preset name); the
	 * renderer turns that exception into this leaf's error.
	 */
	record Leaf(String key, ValueType type, String langKey, NumberBounds bounds,
			Function<ConfigDraft, List<String>> choices, Function<ConfigDraft, Object> read,
			BiFunction<ConfigDraft, String, ConfigDraft> write, Predicate<ConfigDraft> visibleWhen)
			implements ConfigNode {
		public static Leaf of(String key, ValueType type, String langKey,
				Function<ConfigDraft, Object> read, BiFunction<ConfigDraft, String, ConfigDraft> write) {
			return new Leaf(key, type, langKey, NumberBounds.UNBOUNDED, draft -> List.of(), read, write,
					draft -> true);
		}

		public static Leaf bounded(String key, ValueType type, String langKey, NumberBounds bounds,
				Function<ConfigDraft, Object> read, BiFunction<ConfigDraft, String, ConfigDraft> write) {
			return new Leaf(key, type, langKey, bounds, draft -> List.of(), read, write, draft -> true);
		}

		public static Leaf enumerated(String key, String langKey, List<String> choices,
				Function<ConfigDraft, Object> read, BiFunction<ConfigDraft, String, ConfigDraft> write) {
			return new Leaf(key, ValueType.ENUM, langKey, NumberBounds.UNBOUNDED, draft -> choices, read, write,
					draft -> true);
		}

		public static Leaf dynamicChoices(String key, String langKey, Function<ConfigDraft, List<String>> choices,
				Function<ConfigDraft, Object> read, BiFunction<ConfigDraft, String, ConfigDraft> write) {
			return new Leaf(key, ValueType.ENUM, langKey, NumberBounds.UNBOUNDED, choices, read, write,
					draft -> true);
		}

		public static Leaf conditional(String key, ValueType type, String langKey, NumberBounds bounds,
				Predicate<ConfigDraft> visibleWhen, Function<ConfigDraft, Object> read,
				BiFunction<ConfigDraft, String, ConfigDraft> write) {
			return new Leaf(key, type, langKey, bounds, draft -> List.of(), read, write, visibleWhen);
		}

		public List<String> choicesFor(ConfigDraft draft) {
			List<String> declared = choices.apply(draft);
			return declared == null ? List.of() : declared;
		}
	}

	/**
	 * The heading a container is drawn under. Containers are named by where they sit rather than by a field
	 * they carry, so the renderer and the language lock derive one key from one path. Leaves ignore this and
	 * carry their own {@link Leaf#langKey()}, because a leaf key is not always its path (default_range shares
	 * one key between scenes and tags). Bracketed segments are dropped defensively: an operator reads
	 * "Presets", never a JSON pointer.
	 */
	default String headingKey(ConfigPath path) {
		return "rogueengine.config.node." + path.toString()
				.replace(ConfigPath.LIST_SEGMENT, "")
				.replace(ConfigPath.MAP_SEGMENT, "");
	}

	/** Depth first pre-order into a path map. The drift test and the renderer both read the tree here. */
	default Map<ConfigPath, ConfigNode> collect(Map<ConfigPath, ConfigNode> sink) {
		return collectInto(ConfigPath.root(), sink);
	}

	/** Same walk with duplicates kept, so the uniqueness test below is not comparing a set with itself. */
	default List<ConfigPath> walkPaths() {
		List<ConfigPath> out = new ArrayList<>();
		walkInto(ConfigPath.root(), out);
		return List.copyOf(out);
	}

	default void walkInto(ConfigPath parent, List<ConfigPath> sink) {
		ConfigPath here = parent.child(key());
		sink.add(here);
		switch (this) {
			case Group group -> group.children().forEach(child -> child.walkInto(here, sink));
			case Choice choice -> {
				sink.add(here.child(choice.discriminatorKey()));
				choice.variants().values().stream().flatMap(List::stream)
						.forEach(child -> child.walkInto(here, sink));
			}
			case ElementList list -> list.element().apply(0).forEach(child -> child.walkInto(here.listElement(), sink));
			case KeyMap ignored -> sink.add(here.mapValue());
			case Leaf ignored -> {
			}
		}
	}

	default Map<ConfigPath, ConfigNode> collectInto(ConfigPath parent, Map<ConfigPath, ConfigNode> sink) {
		ConfigPath here = parent.child(key());
		sink.put(here, this);
		switch (this) {
			case Group group -> group.children().forEach(child -> child.collectInto(here, sink));
			case Choice choice -> {
				sink.put(here.child(choice.discriminatorKey()), this);
				choice.variants().values().stream().flatMap(List::stream)
						.forEach(child -> child.collectInto(here, sink));
			}
			case ElementList list -> list.element().apply(0).forEach(child -> child.collectInto(here.listElement(), sink));
			case KeyMap ignored -> sink.put(here.mapValue(), this);
			case Leaf ignored -> {
			}
		}
		return sink;
	}

	/** Same walk, paths only, in declaration order. */
	default List<ConfigPath> allPaths() {
		return List.copyOf(collect(new LinkedHashMap<>()).keySet());
	}

	/** Same walk, nodes only, in declaration order. */
	default List<ConfigNode> flatten() {
		return List.copyOf(collect(new LinkedHashMap<>()).values());
	}

	default Map<ConfigPath, ConfigNode> flattenPathMap() {
		return collect(new LinkedHashMap<>());
	}

	/** Resolve a declared node by path; list elements resolve through index zero. */
	default ConfigNode findChild(ConfigPath path) {
		ConfigNode found = collect(new LinkedHashMap<>()).get(path);
		if (found == null) {
			throw new IllegalArgumentException("No such node: " + path);
		}
		return found;
	}
}
