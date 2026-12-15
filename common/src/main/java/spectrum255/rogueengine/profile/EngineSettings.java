package spectrum255.rogueengine.profile;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.ToIntFunction;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.resources.Identifier;

import spectrum255.rogueengine.codec.RangeChecks;

public record EngineSettings(
		int schemaVersion,
		int maxActiveInstances,
		int maxPendingOperations,
		int preloadRadius,
		int preloadChunksPerTick,
		int preloadTickBudgetMs,
		int preloadTimeoutSeconds,
		int archiveMinTickBudgetMs,
		int destroyConfirmationTtlSeconds,
		int quarantineRetentionDays,
		int maxSceneResetVolume,
		Identifier fallbackDimension,
		boolean accessIsolationEnabled,
		List<Identifier> isolatedDimensions,
		List<String> exemptAccessorMods) {
	public static final int DEFAULT_MAX_SCENE_RESET_VOLUME = 4_000_000;

	public static final EngineSettings DEFAULT = new EngineSettings(
			1, 8, 16, 2, 2, 5, 60, 20, 30, 7, DEFAULT_MAX_SCENE_RESET_VOLUME,
			Identifier.withDefaultNamespace("overworld"),
			false, List.of(), List.of());

	public EngineSettings {
		Objects.requireNonNull(fallbackDimension, "fallbackDimension");
		isolatedDimensions = List.copyOf(isolatedDimensions);
		exemptAccessorMods = List.copyOf(exemptAccessorMods);
	}

	/**
	 * One window, read once, and the field it governs. The bounds used to be written twice - as a
	 * {@code Codec.intRange} per field and again as an {@code ||} chain - and the codec copy won every argument
	 * because it refused the document before the chain could speak, which is how an out-of-range value was reported
	 * as "Value 999 outside of range [1:64]" with nothing to say which of eleven keys held it. Range checking lives
	 * behind a named message now, and a window that carries its own accessor cannot be paired with the wrong field.
	 */
	public record Bound(String key, int min, int max, ToIntFunction<EngineSettings> value) {
		MapCodec<Integer> field() {
			return Codec.INT.fieldOf(key);
		}

		MapCodec<Integer> optionalField(int fallback) {
			return Codec.INT.optionalFieldOf(key, fallback);
		}

		Optional<String> refusal(int observed) {
			return RangeChecks.refusal(key, observed, min, max);
		}
	}

	public static final List<Bound> BOUNDS = List.of(
			new Bound("max_active_instances", 1, 64, EngineSettings::maxActiveInstances),
			new Bound("max_pending_operations", 1, 256, EngineSettings::maxPendingOperations),
			new Bound("preload_radius", 0, 8, EngineSettings::preloadRadius),
			new Bound("preload_chunks_per_tick", 1, 64, EngineSettings::preloadChunksPerTick),
			new Bound("preload_tick_budget_ms", 1, 50, EngineSettings::preloadTickBudgetMs),
			new Bound("preload_timeout_seconds", 5, 600, EngineSettings::preloadTimeoutSeconds),
			new Bound("archive_min_tick_budget_ms", 5, 50, EngineSettings::archiveMinTickBudgetMs),
			new Bound("destroy_confirmation_ttl_seconds", 5, 300, EngineSettings::destroyConfirmationTtlSeconds),
			new Bound("quarantine_retention_days", 1, 365, EngineSettings::quarantineRetentionDays),
			new Bound("max_scene_reset_volume", 1, 16_000_000, EngineSettings::maxSceneResetVolume));

	private static Bound bound(String key) {
		return BOUNDS.stream().filter(candidate -> candidate.key().equals(key)).findFirst().orElseThrow();
	}

	/**
	 * Listing every field outside its window in one message is what a reload has to offer an operator: the document
	 * is refused as a whole either way, so the only variable is how many passes over the file it takes to fix it.
	 *
	 * <p>The schema gets its own sentence because "which version do we speak" is a different question from "did the
	 * author nudge a budget too far", and only the second one is answered by a range.</p>
	 */
	public DataResult<EngineSettings> validate() {
		if (schemaVersion != 1) {
			return DataResult.error(() -> "Unsupported engine settings schema_version: " + schemaVersion);
		}
		// A blank id in the accessor whitelist would silently match no caller, so refusing it here beats an
		// operator wondering why an exemption they typed never took effect.
		for (String exempt : exemptAccessorMods) {
			if (exempt == null || exempt.isBlank()) {
				return DataResult.error(() -> "exempt_accessor_mods contains a blank mod id");
			}
		}
		List<Optional<String>> refusals = BOUNDS.stream()
				.map(candidate -> candidate.refusal(candidate.value().applyAsInt(this))).toList();
		Optional<String> unusable = RangeChecks.joined("Engine settings are outside safe bounds", refusals);
		if (unusable.isPresent()) {
			return DataResult.error(() -> unusable.get());
		}
		return DataResult.success(this);
	}

	public static final Codec<EngineSettings> CODEC = RecordCodecBuilder.<EngineSettings>create(instance -> instance.group(
			Codec.INT.fieldOf("schema_version").forGetter(EngineSettings::schemaVersion),
			bound("max_active_instances").field().forGetter(EngineSettings::maxActiveInstances),
			bound("max_pending_operations").field().forGetter(EngineSettings::maxPendingOperations),
			bound("preload_radius").field().forGetter(EngineSettings::preloadRadius),
			bound("preload_chunks_per_tick").field().forGetter(EngineSettings::preloadChunksPerTick),
			bound("preload_tick_budget_ms").field().forGetter(EngineSettings::preloadTickBudgetMs),
			bound("preload_timeout_seconds").field().forGetter(EngineSettings::preloadTimeoutSeconds),
			bound("archive_min_tick_budget_ms").field().forGetter(EngineSettings::archiveMinTickBudgetMs),
			bound("destroy_confirmation_ttl_seconds").field().forGetter(EngineSettings::destroyConfirmationTtlSeconds),
			bound("quarantine_retention_days").field().forGetter(EngineSettings::quarantineRetentionDays),
			bound("max_scene_reset_volume").optionalField(DEFAULT_MAX_SCENE_RESET_VOLUME)
					.forGetter(EngineSettings::maxSceneResetVolume),
			Identifier.CODEC.fieldOf("fallback_dimension").forGetter(EngineSettings::fallbackDimension),
			Codec.BOOL.optionalFieldOf("access_isolation_enabled", false)
					.forGetter(EngineSettings::accessIsolationEnabled),
			Identifier.CODEC.listOf().optionalFieldOf("isolated_dimensions", List.of())
					.forGetter(EngineSettings::isolatedDimensions),
			Codec.STRING.listOf().optionalFieldOf("exempt_accessor_mods", List.of())
					.forGetter(EngineSettings::exemptAccessorMods))
			.apply(instance, EngineSettings::new))
			.validate(EngineSettings::validate);
}
