package spectrum255.rogueengine.profile;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import net.minecraft.resources.Identifier;
import net.minecraft.world.Difficulty;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;

import spectrum255.rogueengine.codec.RangeChecks;

/**
 * One box rule pack: the numbers and mechanics a box plays by. The author edits this as data-pack JSON, the
 * creation path freezes a copy into the profile snapshot, and the world's override file only carries the drift
 * an operator caused afterwards - three layers, each with its own lifetime, so a pack upgrade never silently
 * rewrites a box a player has already tuned.
 *
 * <p>{@link #validate()} is deliberately structural: rule and attribute <em>existence</em> needs the built-in
 * registries, so it is checked by {@code RulePackCatalog} at reload and by {@code BoxRuleApplier} at apply
 * time, which keeps this record usable in unit tests that never boot the registry.</p>
 */
public record RulePack(int schemaVersion, Optional<String> difficulty, Map<String, String> dimensionRules,
		Optional<EnvironmentAttributeMap> environment, List<EntityAttribute> entityAttributes) {
	public static final int CURRENT_SCHEMA = 1;

	/** The namespace {@code Identifier} silently fills in for a bare name, and the one vanilla's own modifiers live in. */
	private static final String VANILLA_NAMESPACE = "minecraft";

	public enum TargetKind {
		ENTITY_TYPE, ENTITY_TAG, ALL
	}

	/** Which entities a group of modifiers lands on. {@code id} is required for type and tag, forbidden for all. */
	public record Target(TargetKind kind, Optional<Identifier> id) {
		public Optional<String> validate() {
			if (kind == TargetKind.ALL && id.isPresent()) {
				return Optional.of("an all target must not name an id");
			}
			if (kind != TargetKind.ALL && id.isEmpty()) {
				return Optional.of("a " + kind.name().toLowerCase(Locale.ROOT) + " target needs an id");
			}
			return Optional.empty();
		}
	}

	/**
	 * A vanilla attribute modifier. The {@code id} is the global identity the runtime keys idempotency on:
	 * re-entering a box replaces rather than stacks, and the rollback path removes exactly these ids.
	 */
	public record ModifierSpec(Identifier id, Identifier attribute, double amount,
			AttributeModifier.Operation operation) {
		/**
		 * Ceiling for an {@code add_value}, and thirty-two times the widest ceiling any vanilla ranged attribute
		 * carries - {@code attack_damage}, {@code follow_range} and {@code max_absorption} stop at 2048. The margin is
		 * deliberate because a bound here is a typo detector and not a design limit: {@code Attribute.sanitizeValue}
		 * returns its argument unchanged, so an attribute that is not a {@code RangedAttribute} - which means most
		 * modded ones - has no clamp of its own, and the engine cannot see far enough into it to call 5000 aggressive.
		 * What it can call a stray digit is a number nobody would design toward and nothing downstream survives.
		 */
		public static final double MAX_ADD_VALUE = 65_536.0;

		/** Cap on a {@code multiplied_*} fraction, where 100 already reads as "times a hundred and one". */
		public static final double MAX_MULTIPLIER = 100.0;

		/**
		 * Both multiplied operations contribute {@code 1 + amount} to the running total, so at -1 the attribute is
		 * zeroed - which an author may mean - and below it the attribute turns negative. On max_health that kills the
		 * entity on the tick it enters the box; on a speed it leaves the physics with nothing to hold.
		 */
		public static final double MIN_MULTIPLIER = -1.0;

		public Optional<String> validate() {
			// Detaching is keyed on this id alone, so an id in the vanilla namespace is a claim on someone else's
			// modifier: entering a box would overwrite it and leaving would delete it. A bare name lands here too
			// because the identifier parser silently prefixes "minecraft".
			if (VANILLA_NAMESPACE.equals(id.getNamespace())) {
				return Optional.of("modifier id " + id + " must be namespaced to the pack's own mod, not "
						+ VANILLA_NAMESPACE + ", because leaving a box removes modifiers by id");
			}
			Optional<String> unusable = amountRefusal();
			if (unusable.isPresent()) {
				return unusable;
			}
			if (attribute == null) {
				return Optional.of("modifier " + id + " needs an attribute");
			}
			return Optional.empty();
		}

		/**
		 * The window the operation decides, in a message that names the modifier whose amount moved.
		 *
		 * <p>Finiteness arrives with the window rather than as a separate sentence: a double range check has to
		 * reject NaN before comparing, because NaN is below neither end, and that was the only thing the earlier
		 * standalone check did. The operation is quoted because it picks which of the two windows applies, and a
		 * reload that says only "amount" leaves the author guessing whether to shrink a value or change a mode.</p>
		 */
		private Optional<String> amountRefusal() {
			String key = "amount of modifier " + id + " (" + operation.getSerializedName() + ")";
			return operation == AttributeModifier.Operation.ADD_VALUE
					? RangeChecks.refusal(key, amount, -MAX_ADD_VALUE, MAX_ADD_VALUE)
					: RangeChecks.refusal(key, amount, MIN_MULTIPLIER, MAX_MULTIPLIER);
		}
	}

	public record EntityAttribute(Target target, boolean applyToPlayer, List<ModifierSpec> attributes) {
		public Optional<String> validate() {
			Optional<String> shape = target.validate();
			if (shape.isPresent()) {
				return shape;
			}
			if (attributes.isEmpty()) {
				return Optional.of("target " + target + " declares no modifier");
			}
			for (ModifierSpec spec : attributes) {
				Optional<String> error = spec.validate();
				if (error.isPresent()) {
					return error;
				}
			}
			return Optional.empty();
		}
	}

	public RulePack {
		// Insertion order is load-bearing: the encoded form feeds profileHash, and a HashMap would let the same
		// pack hash differently on another JVM.
		Map<String, String> ordered = new LinkedHashMap<>();
		if (dimensionRules != null) {
			ordered.putAll(dimensionRules);
		}
		dimensionRules = Collections.unmodifiableMap(ordered);
		entityAttributes = List.copyOf(entityAttributes == null ? List.of() : entityAttributes);
		difficulty = difficulty == null ? Optional.empty() : difficulty;
		environment = environment == null ? Optional.empty() : environment;
	}

	/** Answers the difficulty the name selects, case insensitively, without trusting {@code byName}'s null handling. */
	public static Optional<Difficulty> parseDifficulty(String name) {
		for (Difficulty value : Difficulty.values()) {
			if (value.getSerializedName().equalsIgnoreCase(name)) {
				return Optional.of(value);
			}
		}
		return Optional.empty();
	}

	public Optional<String> validate() {
		if (schemaVersion != CURRENT_SCHEMA) {
			return Optional.of("unsupported rule pack schema_version " + schemaVersion);
		}
		if (difficulty.isPresent() && parseDifficulty(difficulty.get()).isEmpty()) {
			return Optional.of("unknown difficulty " + difficulty.get());
		}
		for (String key : dimensionRules.keySet()) {
			// A bare name is not rejected by the identifier parser - it silently gains the minecraft namespace -
			// while the pack format stores keys verbatim as GameRule.getIdentifier() prints them, so demanding
			// the namespace here is what keeps a typo in a modded rule id from becoming a phantom vanilla rule.
			if (!key.contains(":") || Identifier.tryParse(key) == null) {
				return Optional.of("rule name " + key + " must be a namespace:id");
			}
		}
		Set<Identifier> seen = new HashSet<>();
		for (EntityAttribute attribute : entityAttributes) {
			Optional<String> error = attribute.validate();
			if (error.isPresent()) {
				return error;
			}
			for (ModifierSpec spec : attribute.attributes()) {
				if (!seen.add(spec.id())) {
					return Optional.of("duplicate modifier id " + spec.id());
				}
			}
		}
		return Optional.empty();
	}

	/** The dimension rules rendered the way the vanilla command reports them, for logs and the config screen. */
	public Map<String, String> readableRules() {
		Map<String, String> out = new LinkedHashMap<>();
		dimensionRules.forEach((key, value) -> out.put(key.toLowerCase(Locale.ROOT), value));
		return Collections.unmodifiableMap(out);
	}
}
