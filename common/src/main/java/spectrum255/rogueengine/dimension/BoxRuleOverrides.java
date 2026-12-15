package spectrum255.rogueengine.dimension;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.resources.Identifier;

/**
 * What an operator changed on a live box, as a sparse diff over the frozen snapshot. Only touched entries are
 * written, so upgrading a rule pack later still reaches the values nobody overrode.
 */
public record BoxRuleOverrides(Optional<String> difficulty, Map<String, String> dimensionRules,
		Set<Identifier> entityAttributesDisabled) {
	public static final BoxRuleOverrides EMPTY = new BoxRuleOverrides(Optional.empty(), Map.of(), Set.of());

	public BoxRuleOverrides {
		// Insertion order keeps the file stable across rewrites, so a diff of the same state is byte identical.
		dimensionRules = Collections.unmodifiableMap(new LinkedHashMap<>(dimensionRules));
		entityAttributesDisabled = Collections.unmodifiableSet(new LinkedHashSet<>(entityAttributesDisabled));
	}

	public boolean isEmpty() {
		return difficulty.isEmpty() && dimensionRules.isEmpty() && entityAttributesDisabled.isEmpty();
	}

	/**
	 * The edit helpers answer a new value rather than mutating, so the file shape stays the single source of
	 * truth and every caller (mixin write-through, command, destroy) writes the same way.
	 */
	public BoxRuleOverrides withDimensionRule(String key, String value) {
		if (value.equals(dimensionRules.get(key))) {
			return this;
		}
		Map<String, String> next = new LinkedHashMap<>(dimensionRules);
		next.put(key, value);
		return new BoxRuleOverrides(difficulty, next, entityAttributesDisabled);
	}

	public BoxRuleOverrides withoutDimensionRule(String key) {
		if (!dimensionRules.containsKey(key)) {
			return this;
		}
		Map<String, String> next = new LinkedHashMap<>(dimensionRules);
		next.remove(key);
		return new BoxRuleOverrides(difficulty, next, entityAttributesDisabled);
	}

	public BoxRuleOverrides withDifficulty(Optional<String> value) {
		return value.equals(difficulty) ? this
				: new BoxRuleOverrides(value, dimensionRules, entityAttributesDisabled);
	}

	public BoxRuleOverrides withAttributeDisabled(Identifier attribute, boolean disabled) {
		Set<Identifier> next = new LinkedHashSet<>(entityAttributesDisabled);
		if (!(disabled ? next.add(attribute) : next.remove(attribute))) {
			return this;
		}
		return new BoxRuleOverrides(difficulty, dimensionRules, next);
	}

	// Keys stay strings so this record and RulePack.dimensionRules express the same thing the same way;
	// RulePackCatalog.validateAgainstRegistries is what proves a key names a real gamerule.
	public static final Codec<BoxRuleOverrides> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			Codec.STRING.optionalFieldOf("difficulty").forGetter(BoxRuleOverrides::difficulty),
			Codec.unboundedMap(Codec.STRING, Codec.STRING).optionalFieldOf("dimension_rules", Map.of())
					.forGetter(BoxRuleOverrides::dimensionRules),
			Identifier.CODEC.listOf().optionalFieldOf("entity_attributes_disabled", List.of())
					.forGetter(overrides -> List.copyOf(overrides.entityAttributesDisabled())))
			.apply(instance, (difficulty, rules, disabled) -> new BoxRuleOverrides(difficulty, rules,
					new LinkedHashSet<>(disabled))));
}
