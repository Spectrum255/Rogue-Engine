package spectrum255.rogueengine.profile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import com.google.gson.JsonElement;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;

import spectrum255.rogueengine.worldgen.BoundedNoiseGenerator;
import spectrum255.rogueengine.worldgen.CentralIslandGenerator;
import spectrum255.rogueengine.worldgen.FullChaosGenerator;
import spectrum255.rogueengine.worldgen.NoiseChaosGenerator;
import spectrum255.rogueengine.worldgen.PresetChaosGenerator;
import spectrum255.rogueengine.worldgen.WorldGenParameterResolver;
import spectrum255.rogueengine.worldgen.WorldGenParameters;

public record ResolvedBoxProfile(
		BoxProfile profile,
		Holder<DimensionType> dimensionType,
		ChunkGenerator generator,
		BoxProfile materializedProfile,
		Optional<WorldGenParameters> worldGenParameters) {
	public ResolvedBoxProfile {
		Objects.requireNonNull(profile, "profile");
		Objects.requireNonNull(dimensionType, "dimensionType");
		Objects.requireNonNull(generator, "generator");
		Objects.requireNonNull(materializedProfile, "materializedProfile");
		Objects.requireNonNull(worldGenParameters, "worldGenParameters");
	}

	public LevelStem levelStem() {
		return new LevelStem(dimensionType, generator);
	}

	public static ResolvedBoxProfile resolve(BoxProfile profile, HolderLookup.Provider registries,
			HolderLookup.Provider reloadableRegistries, long seed) {
		// The reloadable registry is where rogueengine:rulepack lives, same as the template lookup below.
		// Freezing happens before anything else so every branch below, and every snapshot built from it, sees
		// content rather than a name that a later datapack reload could take away. The lookup is guarded by the
		// emptiness check because a rule-less profile must not start requiring the registry to exist at all.
		if (!profile.rules().isEmpty()) {
			profile = profile.withRules(inlineRules(profile, RulePackCatalog.from(reloadableRegistries)::get));
		}
		profile.validate().getOrThrow();
		// The family is checked against the registry rather than against the document because an id is only a name
		// until a pack says what it clones. This is the creation gate: a box built from a family that does not
		// exist would have a satellite dimension that never arrives. Restarting boxes skip resolve entirely — the
		// snapshot carries the materialised generator — so a role deleted since cannot strand an existing box.
		if (!profile.dimensions().family().isEmpty()) {
			FamilyRoleCatalog.from(reloadableRegistries).checkFamily(profile.dimensions().family())
					.ifPresent(message -> {
						throw new IllegalArgumentException(message);
					});
		}
		Holder<DimensionType> dimensionType = registries.lookupOrThrow(Registries.DIMENSION_TYPE)
				.getOrThrow(ResourceKey.create(Registries.DIMENSION_TYPE, profile.dimensionType()));
		if (profile.generator() instanceof BoxProfile.StemGenerator stem) {
			LevelStem levelStem = findStem(registries, stem.id());
			ensureDimensionType(levelStem, profile.dimensionType());
			return plain(profile, dimensionType, levelStem.generator());
		}
		if (profile.generator() instanceof BoxProfile.InlineGenerator inline) {
			return plain(profile, dimensionType, inline.value());
		}
		BoxProfile.TemplateGenerator templateGenerator = (BoxProfile.TemplateGenerator) profile.generator();
		WorldGenTemplate template = WorldGenTemplateCatalog.from(reloadableRegistries).get(templateGenerator.id())
				.orElseThrow(() -> new IllegalArgumentException("Unknown worldgen template: " + templateGenerator.id()));
		LevelStem baseStem = findStem(registries, template.baseStem());
		ensureDimensionType(baseStem, profile.dimensionType());
		if (template.generatorKind().equals("map_pool")) {
			return materializedBase(profile, dimensionType, template, baseStem.generator());
		}
		return materializeTemplate(profile, dimensionType, template, baseStem, seed);
	}

	/** A source of packs, split out so the inlining is testable without a registry. */
	@FunctionalInterface
	public interface RulePackSource {
		Optional<RulePack> find(Identifier id);
	}

	/**
	 * Freezes every reference into the content it names, so a box built today keeps its rules after the pack is
	 * edited or deleted tomorrow. Creation is strict: an unresolvable id or an unknown rule name fails the
	 * whole box rather than applying half a pack.
	 *
	 * <p>Every pack is checked the same way, whether it came from a reference or was typed into the document, and
	 * the modifier ids are then checked across the whole box. {@link RulePack#validate()} can only see one pack's
	 * interior, and two packs that name the same id collide in the one place an operator has: the disable switch
	 * works by id, so switching the shared id off would take away the entry the other pack was promising.</p>
	 */
	public static List<RuleBinding> inlineRules(BoxProfile profile, RulePackSource source) {
		if (profile.rules().isEmpty()) {
			return profile.rules();
		}
		List<RuleBinding> out = new ArrayList<>();
		List<String> named = new ArrayList<>();
		for (int index = 0; index < profile.rules().size(); index++) {
			RuleBinding binding = profile.rules().get(index);
			RulePack pack;
			String name;
			if (binding instanceof RuleBinding.InlinedRulePack inlined) {
				pack = inlined.pack();
				name = "inline rule pack #" + (index + 1);
			} else {
				Identifier id = ((RuleBinding.RuleReference) binding).id();
				pack = source.find(id).orElseThrow(() -> new IllegalArgumentException("Unknown rule pack: " + id));
				name = "rule pack " + id;
			}
			RulePackCatalog.validateAgainstRegistries(pack).ifPresent(message -> {
				throw new IllegalArgumentException(name + " is invalid: " + message);
			});
			out.add(new RuleBinding.InlinedRulePack(pack));
			named.add(name);
		}
		ensureUniqueModifierIds(out, named);
		return List.copyOf(out);
	}

	private static void ensureUniqueModifierIds(List<RuleBinding> inlined, List<String> named) {
		// A repeated id inside one pack is left to RulePack#validate, which names the pack it belongs to. This pass
		// only sees the case no single pack can notice: two packs that never met.
		Map<Identifier, Integer> firstSeen = new LinkedHashMap<>();
		for (int index = 0; index < inlined.size(); index++) {
			for (RulePack.EntityAttribute entry : ((RuleBinding.InlinedRulePack) inlined.get(index)).pack()
					.entityAttributes()) {
				for (RulePack.ModifierSpec spec : entry.attributes()) {
					Integer first = firstSeen.putIfAbsent(spec.id(), index);
					if (first != null && first != index) {
						throw new IllegalArgumentException("Rule modifier " + spec.id() + " is declared by "
								+ named.get(first) + " and by " + named.get(index)
								+ "; a box has to name each modifier once");
					}
				}
			}
		}
	}

	public static ResolvedBoxProfile materializeTemplate(BoxProfile profile, Holder<DimensionType> dimensionType,
			WorldGenTemplate template, LevelStem baseStem, long seed) {
		profile.validate().getOrThrow();
		if (!(profile.generator() instanceof BoxProfile.TemplateGenerator templateGenerator)) {
			throw new IllegalArgumentException("Profile does not reference a worldgen template");
		}
		template.validate().getOrThrow();
		ensureDimensionType(baseStem, profile.dimensionType());
		if (!(baseStem.generator() instanceof NoiseBasedChunkGenerator noiseGenerator)) {
			throw new IllegalArgumentException("Worldgen templates require a NoiseBasedChunkGenerator base stem");
		}
		JsonElement templateJson = WorldGenTemplateCodec.CODEC.encodeStart(JsonOps.INSTANCE, template).result().orElseThrow();
		String templateHash = ProfileSnapshot.sha256(templateJson.toString());
		WorldGenParameters parameters = WorldGenParameterResolver.resolve(template, templateHash, templateGenerator, seed);
		ChunkGenerator generated = switch (template.generatorKind()) {
			case "noise_chaos" -> NoiseChaosGenerator.create(
					noiseGenerator.getBiomeSource(), noiseGenerator.generatorSettings().value(), parameters.noise());
			case "full_chaos" -> FullChaosGenerator.create(
					noiseGenerator.getBiomeSource(), noiseGenerator.generatorSettings().value(), parameters.noise());
			case "preset_chaos" -> PresetChaosGenerator.create(
					noiseGenerator.getBiomeSource(), noiseGenerator.generatorSettings().value(), parameters.noise());
			case "central_island" -> {
				// The island's constants and the dimension's window come from two different data pack files, and a
				// template cannot see which dimension will host it. This is the first place both are in hand, and the
				// place to say so: an island above the ceiling still builds, and the spawn column it derives puts
				// the player in nothing.
				DimensionType hosted = dimensionType.value();
				template.island().worldFitRefusal(hosted.minY(), hosted.height()).ifPresent(reason -> {
					throw new IllegalArgumentException(reason);
				});
				yield CentralIslandGenerator.create(noiseGenerator, template.terrainBoundary(), template.island());
			}
			default -> throw new IllegalArgumentException("Unsupported worldgen template: " + template.generatorKind());
		};
		ChunkGenerator generator = applyTerrainBoundary(profile, template, generated);
		// Rules survive the materialisation, and a profile that still carries references has to stay v3 so that no
		// older reader is handed a document whose rule section it would quietly drop. The independence floor rides
		// along for the same reason: below it a document has nowhere to keep a family, and this is the very document
		// the box is rebuilt from after a restart.
		int shape = profile.rules().isEmpty() ? 2 : 3;
		BoxProfile materialized = new BoxProfile(
				Math.max(shape, Math.min(profile.schemaVersion(), BoxProfile.CURRENT_SCHEMA)),
				profile.dimensionType(),
				new BoxProfile.InlineGenerator("inline", generator),
				profile.seed(),
				profile.spawn(),
				profile.border(),
				profile.dimensions(),
				profile.respawn(),
				profile.rules());
		return new ResolvedBoxProfile(profile, dimensionType, generator, materialized, Optional.of(parameters));
	}

	private static ResolvedBoxProfile plain(BoxProfile profile, Holder<DimensionType> dimensionType, ChunkGenerator generator) {
		return new ResolvedBoxProfile(profile, dimensionType, generator, profile, Optional.empty());
	}

	private static ResolvedBoxProfile materializedBase(BoxProfile profile, Holder<DimensionType> dimensionType,
			WorldGenTemplate template, ChunkGenerator generator) {
		ChunkGenerator bounded = applyTerrainBoundary(profile, template, generator);
		BoxProfile materialized = new BoxProfile(
				profile.schemaVersion(),
				profile.dimensionType(),
				new BoxProfile.InlineGenerator("inline", bounded),
				profile.seed(),
				profile.spawn(),
				profile.border(),
				profile.dimensions(),
				profile.respawn(),
				profile.rules());
		return new ResolvedBoxProfile(profile, dimensionType, bounded, materialized, Optional.empty());
	}

	private static ChunkGenerator applyTerrainBoundary(BoxProfile profile, WorldGenTemplate template,
			ChunkGenerator generator) {
		TerrainBoundary boundary = template.terrainBoundary();
		if (boundary == null) {
			return generator;
		}
		if (!(generator instanceof NoiseBasedChunkGenerator noiseGenerator)
				&& !(template.generatorKind().equals("central_island") && generator instanceof CentralIslandGenerator)) {
			throw new IllegalArgumentException("Terrain boundaries require a NoiseBasedChunkGenerator");
		}
		DataResult<TerrainBoundary> validation = boundary.validateWithin(profile.border());
		if (validation.result().isEmpty()) {
			throw new IllegalArgumentException(validation.error().orElseThrow().message());
		}
		if (profile.spawn() instanceof BoxProfile.FixedSpawn fixed
				&& !boundary.contains(fixed.x(), fixed.z())) {
			throw new IllegalArgumentException("Fixed spawn must be inside the template terrain boundary");
		}
		if (generator instanceof CentralIslandGenerator) {
			return generator;
		}
		return BoundedNoiseGenerator.create((NoiseBasedChunkGenerator) generator, boundary, boundary.outsideMode());
	}

	private static LevelStem findStem(HolderLookup.Provider registries, Identifier id) {
		return registries.lookupOrThrow(Registries.LEVEL_STEM).listElements()
				.filter(holder -> holder.key().identifier().equals(id))
				.findFirst()
				.map(holder -> holder.value())
				.orElseThrow(() -> new IllegalArgumentException("Unknown LevelStem: " + id));
	}

	private static void ensureDimensionType(LevelStem stem, Identifier expected) {
		if (stem.type().unwrapKey().isPresent()
				&& !stem.type().unwrapKey().orElseThrow().identifier().equals(expected)) {
			throw new IllegalArgumentException("LevelStem dimension type does not match profile: " + expected);
		}
	}
}
