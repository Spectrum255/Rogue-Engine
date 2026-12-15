package spectrum255.rogueengine.profile;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.tool.DatapackAuthoringService;

/**
 * Where rule packs come from: the data-pack registry {@code rogueengine:rulepack}, with the local authoring
 * folder behind it so a hand-written pack is visible before it is registered by a reload.
 */
public final class RulePackCatalog {
	public static final ResourceKey<Registry<RulePack>> REGISTRY_KEY =
			ResourceKey.createRegistryKey(RogueEngine.id("rulepack"));

	private final HolderLookup.RegistryLookup<RulePack> registry;
	private final DatapackAuthoringService local;

	public RulePackCatalog(HolderLookup.RegistryLookup<RulePack> registry) {
		this(registry, null);
	}

	RulePackCatalog(HolderLookup.RegistryLookup<RulePack> registry, DatapackAuthoringService local) {
		this.registry = registry;
		this.local = local;
	}

	public static void register() {
		// The gated codec, so a misspelt rule name fails the pack at /reload instead of decoding to "absent" and
		// leaving the pack looking applied while it changes nothing.
		RogueEngine.platform().registerReloadableDatapackRegistry(REGISTRY_KEY, RulePackCodec.REGISTRY_CODEC);
	}

	public static RulePackCatalog from(HolderLookup.Provider registries) {
		return optionalFrom(registries).orElseThrow(() -> new IllegalStateException("Missing registry: " + REGISTRY_KEY));
	}

	/**
	 * The non-throwing sibling, for paths that must keep working when no data pack has published the registry yet:
	 * a box loads from the packs frozen into its profile, so only a leftover reference can miss this one.
	 */
	public static Optional<RulePackCatalog> optionalFrom(HolderLookup.Provider registries) {
		return registries.lookup(REGISTRY_KEY).map(registry -> new RulePackCatalog(registry,
				new DatapackAuthoringService(DatapackAuthoringService.configRoot())));
	}

	public Optional<RulePack> get(Identifier id) {
		Optional<RulePack> registered = registry.get(ResourceKey.create(REGISTRY_KEY, id)).map(Holder::value);
		if (registered.isPresent() || local == null) {
			return registered;
		}
		return Optional.ofNullable(local.rulePacks().get(id));
	}

	public Set<Identifier> ids() {
		Set<Identifier> ids = new LinkedHashSet<>();
		registry.listElementIds().forEach(key -> ids.add(key.identifier()));
		if (local != null) {
			ids.addAll(local.rulePacks().keySet());
		}
		return Set.copyOf(ids);
	}

	/**
	 * Checks every registry-backed name in the pack. Structure alone ({@link RulePack#validate()}) cannot do
	 * this, and a name that does not resolve must not be applied as "no change".
	 */
	public static Optional<String> validateAgainstRegistries(RulePack pack) {
		for (String key : pack.dimensionRules().keySet()) {
			Identifier id = Identifier.tryParse(key);
			if (id == null || !BuiltInRegistries.GAME_RULE.containsKey(id)) {
				return Optional.of("no such game rule: " + key);
			}
		}
		for (RulePack.EntityAttribute attribute : pack.entityAttributes()) {
			if (attribute.target().kind() == RulePack.TargetKind.ENTITY_TYPE
					&& !BuiltInRegistries.ENTITY_TYPE.containsKey(attribute.target().id().orElseThrow())) {
				return Optional.of("no such entity type: " + attribute.target().id().orElseThrow());
			}
			// A tag that does not exist, or exists with nobody in it, is the same failure seen from the box: the
			// entry applies to no entity at all, and an author reading the pack back cannot tell that from a
			// working tag. This is the only place the name can be checked, because the matching itself runs
			// against whatever the registry says and a wrong name simply matches nothing.
			if (attribute.target().kind() == RulePack.TargetKind.ENTITY_TAG) {
				Identifier tagId = attribute.target().id().orElseThrow();
				TagKey<EntityType<?>> tag = TagKey.create(Registries.ENTITY_TYPE, tagId);
				if (!BuiltInRegistries.ENTITY_TYPE.getTagOrEmpty(tag).iterator().hasNext()) {
					return Optional.of("entity tag " + tagId + " does not exist or has no members");
				}
			}
			for (RulePack.ModifierSpec spec : attribute.attributes()) {
				if (!BuiltInRegistries.ATTRIBUTE.containsKey(spec.attribute())) {
					return Optional.of("no such attribute: " + spec.attribute());
				}
			}
		}
		return Optional.empty();
	}
}
