package spectrum255.rogueengine.instance;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;

import net.minecraft.core.HolderLookup;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.map.SceneSelectionSnapshot;
import spectrum255.rogueengine.profile.BoxProfile;
import spectrum255.rogueengine.profile.BoxProfileCodec;
import spectrum255.rogueengine.profile.ProfileSnapshot;
import spectrum255.rogueengine.profile.ResolvedBoxProfile;

public record BoxDefinition(
		UUID instanceId,
		Identifier profileId,
		String profileJson,
		String profileHash,
		String dependencyHash,
		String levelStemJson,
		long seed,
		SceneSelectionSnapshot sceneSnapshot) {
	public BoxDefinition {
		Objects.requireNonNull(instanceId, "instanceId");
		Objects.requireNonNull(profileId, "profileId");
		if (profileJson == null || profileJson.isBlank() || profileHash == null || profileHash.isBlank()
				|| dependencyHash == null || dependencyHash.isBlank() || levelStemJson == null || levelStemJson.isBlank()) {
			throw new IllegalArgumentException("Box definition snapshots are required");
		}
		if (sceneSnapshot != null && !sceneSnapshot.instanceId().equals(instanceId)) {
			throw new IllegalArgumentException("Scene snapshot instance UUID does not match box UUID");
		}
	}

	public BoxDefinition(UUID instanceId, Identifier profileId, String profileJson, String profileHash,
			String dependencyHash, String levelStemJson, long seed) {
		this(instanceId, profileId, profileJson, profileHash, dependencyHash, levelStemJson, seed, null);
	}

	public static BoxDefinition capture(UUID instanceId, Identifier profileId, ResolvedBoxProfile resolved,
			long seed, HolderLookup.Provider registries) {
		ProfileSnapshot snapshot = ProfileSnapshot.capture(resolved, registries);
		return new BoxDefinition(instanceId, profileId, snapshot.profileJson(), snapshot.profileHash(),
				snapshot.dependencyHash(), snapshot.levelStemJson(), seed);
	}

	public static BoxDefinition capture(UUID instanceId, Identifier profileId, ResolvedBoxProfile resolved,
			long seed, HolderLookup.Provider registries, SceneSelectionSnapshot sceneSnapshot) {
		BoxDefinition base = capture(instanceId, profileId, resolved, seed, registries);
		return new BoxDefinition(instanceId, profileId, base.profileJson(), base.profileHash(),
				base.dependencyHash(), base.levelStemJson(), seed, sceneSnapshot);
	}

	// The frozen profile JSON is re-decoded on every teleport, settlement and health self-check, which is a full
	// JsonParser pass plus a Codec resolution against the live registries. Keyed by the profile JSON itself, so two
	// boxes that froze identical content share one decoded instance and a box that can no longer be decoded never
	// caches a placeholder. The whole table is dropped on a data pack reload, the only moment the registries the
	// profile was resolved against change out from under it.
	private static final ConcurrentHashMap<String, BoxProfile> PROFILE_CACHE = new ConcurrentHashMap<>();

	public BoxProfile profile(HolderLookup.Provider registries) {
		BoxProfile cached = PROFILE_CACHE.get(profileJson);
		if (cached != null) {
			return cached;
		}
		JsonElement json = JsonParser.parseString(profileJson);
		BoxProfile profile = BoxProfileCodec.CODEC.parse(RegistryOps.create(JsonOps.INSTANCE, registries), json)
				.getOrThrow();
		PROFILE_CACHE.put(profileJson, profile);
		return profile;
	}

	/**
	 * Drops every memoized profile. Called from the server data pack reload hook, because a reload replaces the
	 * registries the profiles were resolved against; leaving stale holders cached would hand a box a profile pointing
	 * at data that no longer exists.
	 */
	public static void invalidateProfileCache() {
		PROFILE_CACHE.clear();
	}

	/**
	 * The frozen profile, or empty when it can no longer be decoded because the data it was frozen with is gone.
	 * Callers that only need to know whether the box is still readable use this; the restore path keeps using
	 * {@link #profile(HolderLookup.Provider)} so a broken box is reported by the restore gate instead of silently
	 * disappearing from a command.
	 */
	public Optional<BoxProfile> tryProfile(HolderLookup.Provider registries) {
		try {
			return Optional.of(profile(registries));
		} catch (RuntimeException exception) {
			RogueEngine.LOGGER.warn("Could not decode the frozen profile of box {}", instanceId, exception);
			return Optional.empty();
		}
	}
}
