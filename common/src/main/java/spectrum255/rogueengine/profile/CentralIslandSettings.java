package spectrum255.rogueengine.profile;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.util.StringRepresentable;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;

import spectrum255.rogueengine.codec.Bounds;
import spectrum255.rogueengine.codec.RangeChecks;

public record CentralIslandSettings(
		SurfaceMode surfaceMode,
		int centerY,
		int maxThickness,
		double bottomTaper,
		double surfaceRoughness,
		double edgeNoise,
		Optional<CustomLayers> customLayers) {
	/** The thickest island the generator builds, and therefore the deepest ore window that can ever be reached. */
	public static final int MIN_THICKNESS = 16;
	public static final int MAX_THICKNESS = 256;

	/**
	 * Every whole-number window an island document has to stay inside, declared next to the field it governs. The
	 * configuration screen builds its leaf ranges from these lists, so an editor cannot offer a value the reload
	 * would refuse, and a window cannot be edited in one copy only.
	 */
	public static final List<Bounds.IntBound<CentralIslandSettings>> INT_BOUNDS = List.of(
			// The absolute range is the widest span any dimension type can have. Which dimension a template actually
			// lands in is a box-profile decision, compared in worldFitRefusal.
			new Bounds.IntBound<>("center_y", DimensionType.MIN_Y, DimensionType.MAX_Y,
					CentralIslandSettings::centerY),
			new Bounds.IntBound<>("max_thickness", MIN_THICKNESS, MAX_THICKNESS,
					CentralIslandSettings::maxThickness));

	public static final List<Bounds.DecimalBound<CentralIslandSettings>> DECIMAL_BOUNDS = List.of(
			new Bounds.DecimalBound<>("bottom_taper", 0.25, 4.0, CentralIslandSettings::bottomTaper),
			new Bounds.DecimalBound<>("surface_roughness", 0.0, 32.0, CentralIslandSettings::surfaceRoughness),
			new Bounds.DecimalBound<>("edge_noise", 0.0, 1.0, CentralIslandSettings::edgeNoise));

	/**
	 * The windows are checked in {@link #validate()} rather than by {@code Codec.intRange} per field, so a refusal
	 * names the key that moved instead of reading "Value 8 outside of range [16:256]" against a document with six
	 * numbers. They still hold on the read path, because the codec runs that same check.
	 */
	public static final Codec<CentralIslandSettings> CODEC = RecordCodecBuilder.<CentralIslandSettings>create(
			instance -> instance.group(
			SurfaceMode.CODEC.fieldOf("surface_mode").forGetter(CentralIslandSettings::surfaceMode),
			Codec.INT.fieldOf("center_y").forGetter(CentralIslandSettings::centerY),
			Codec.INT.fieldOf("max_thickness").forGetter(CentralIslandSettings::maxThickness),
			Codec.DOUBLE.fieldOf("bottom_taper").forGetter(CentralIslandSettings::bottomTaper),
			Codec.DOUBLE.fieldOf("surface_roughness").forGetter(CentralIslandSettings::surfaceRoughness),
			Codec.DOUBLE.fieldOf("edge_noise").forGetter(CentralIslandSettings::edgeNoise),
			CustomLayers.CODEC.optionalFieldOf("custom_layers").forGetter(CentralIslandSettings::customLayers))
			.apply(instance, CentralIslandSettings::new))
			.validate(CentralIslandSettings::validate);

	public CentralIslandSettings {
		Objects.requireNonNull(surfaceMode, "surfaceMode");
		Objects.requireNonNull(customLayers, "customLayers");
	}

	public DataResult<CentralIslandSettings> validate() {
		Optional<String> unusable = Bounds.joined("Invalid central island parameters", this, INT_BOUNDS,
				DECIMAL_BOUNDS);
		if (unusable.isPresent()) {
			return DataResult.error(() -> unusable.get());
		}
		if (surfaceMode == SurfaceMode.CUSTOM_LAYERS) {
			if (customLayers.isEmpty()) {
				return DataResult.error(() -> "custom_layers is required for custom layer islands");
			}
			return customLayers.get().validate().map(ignored -> this);
		}
		if (customLayers.isPresent()) {
			return DataResult.error(() -> "custom_layers is only valid for custom layer islands");
		}
		return DataResult.success(this);
	}

	/**
	 * Whether this island can be built inside the dimension the box actually resolved against, as opposed to inside
	 * some dimension the author had in mind while writing the template.
	 *
	 * <p>This cannot live in {@link #validate()}: the dimension type is a separate data pack file, and the engine
	 * documents raising its {@code min_y} and {@code height}, so a fixed window here would either refuse legal
	 * content or accept an island floating in nothing. Deciding at resolution is the first moment both halves are in
	 * one place. A floating island is not a cosmetic failure either - the spawn column is derived from it, and
	 * anything placed above the ceiling is outside the world the player is dropped into.</p>
	 *
	 * @param minY the resolved dimension type's lowest row
	 * @param height the resolved dimension type's vertical size in blocks
	 */
	public Optional<String> worldFitRefusal(int minY, int height) {
		int ceiling = minY + height - 1;
		if (centerY < minY || spawnY() > ceiling) {
			return Optional.of("central island center_y=" + centerY + ", whose surface spawns a player at y="
					+ spawnY() + ", does not fit a dimension spanning y=" + minY + ".." + ceiling
					+ "; move center_y in the worldgen template, or raise min_y and height in the dimension type");
		}
		return Optional.empty();
	}

	public int spawnY() {
		return centerY + 1;
	}

	public enum SurfaceMode implements StringRepresentable {
		VANILLA_SURFACE("vanilla_surface"),
		CUSTOM_LAYERS("custom_layers");

		public static final Codec<SurfaceMode> CODEC = StringRepresentable.fromEnum(SurfaceMode::values);
		private final String id;

		SurfaceMode(String id) {
			this.id = id;
		}

		@Override
		public String getSerializedName() {
			return id;
		}
	}

	public record CustomLayers(
			BlockState topBlock,
			BlockState soilBlock,
			BlockState rockBlock,
			int topDepth,
			int soilDepth,
			Optional<BlockState> oreBlock,
			double oreChance,
			int oreMinDepth,
			int oreMaxDepth) {
		/**
		 * {@code ore_min_depth} and {@code ore_max_depth} count downward from the island surface, so a window past
		 * MAX_THICKNESS is not aggressive tuning - it is a key that stopped meaning anything, and an author who sets
		 * {@code ore_max_depth: 4096} believes they have ore somewhere they will never see it.
		 */
		public static final List<Bounds.IntBound<CustomLayers>> INT_BOUNDS = List.of(
				new Bounds.IntBound<>("top_depth", 1, 16, CustomLayers::topDepth),
				new Bounds.IntBound<>("soil_depth", 0, 64, CustomLayers::soilDepth),
				new Bounds.IntBound<>("ore_min_depth", 0, MAX_THICKNESS, CustomLayers::oreMinDepth),
				new Bounds.IntBound<>("ore_max_depth", 0, MAX_THICKNESS, CustomLayers::oreMaxDepth));

		public static final List<Bounds.DecimalBound<CustomLayers>> DECIMAL_BOUNDS = List.of(
				new Bounds.DecimalBound<>("ore_chance", 0.0, 1.0, CustomLayers::oreChance));

		public static final Codec<CustomLayers> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				BlockState.FULL_CODEC.fieldOf("top_block").forGetter(CustomLayers::topBlock),
				BlockState.FULL_CODEC.fieldOf("soil_block").forGetter(CustomLayers::soilBlock),
				BlockState.FULL_CODEC.fieldOf("rock_block").forGetter(CustomLayers::rockBlock),
				Codec.INT.fieldOf("top_depth").forGetter(CustomLayers::topDepth),
				Codec.INT.fieldOf("soil_depth").forGetter(CustomLayers::soilDepth),
				BlockState.FULL_CODEC.optionalFieldOf("ore_block").forGetter(CustomLayers::oreBlock),
				Codec.DOUBLE.fieldOf("ore_chance").forGetter(CustomLayers::oreChance),
				Codec.INT.fieldOf("ore_min_depth").forGetter(CustomLayers::oreMinDepth),
				Codec.INT.fieldOf("ore_max_depth").forGetter(CustomLayers::oreMaxDepth))
				.apply(instance, CustomLayers::new));

		public CustomLayers {
			Objects.requireNonNull(topBlock, "topBlock");
			Objects.requireNonNull(soilBlock, "soilBlock");
			Objects.requireNonNull(rockBlock, "rockBlock");
			Objects.requireNonNull(oreBlock, "oreBlock");
		}

		public DataResult<CustomLayers> validate() {
			List<Optional<String>> unusable = new ArrayList<>(
					Bounds.refusals(this, INT_BOUNDS, DECIMAL_BOUNDS));
			unusable.add(air("top_block", topBlock));
			unusable.add(air("soil_block", soilBlock));
			unusable.add(air("rock_block", rockBlock));
			unusable.add(oreBlock.flatMap(block -> air("ore_block", block)));
			if (oreMaxDepth < oreMinDepth) {
				unusable.add(Optional.of("\"ore_max_depth\": " + oreMaxDepth + " is above \"ore_min_depth\": "
						+ oreMinDepth + ", so no ore would ever place"));
			}
			Optional<String> refusal = RangeChecks.joined("Invalid custom island layers", unusable);
			if (refusal.isPresent()) {
				return DataResult.error(() -> refusal.get());
			}
			return DataResult.success(this);
		}

		private static Optional<String> air(String key, BlockState state) {
			return state.isAir() ? Optional.of('"' + key + "\": air cannot build an island layer") : Optional.empty();
		}
	}
}
