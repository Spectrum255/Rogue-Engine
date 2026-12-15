package spectrum255.rogueengine.profile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import com.mojang.serialization.JsonOps;

import net.minecraft.core.HolderLookup;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.level.dimension.LevelStem;

public record ProfileSnapshot(String profileJson, String profileHash, String dependencyHash, String levelStemJson) {
	public static ProfileSnapshot capture(ResolvedBoxProfile resolved, HolderLookup.Provider registries) {
		RegistryOps<com.google.gson.JsonElement> jsonOps = RegistryOps.create(JsonOps.INSTANCE, registries);
		// getOrThrow carries the DataResult partials: a bare orElseThrow() reported only
		// "No value present", which made loader-side codec differences impossible to diagnose.
		String profileJson = BoxProfileCodec.CODEC.encodeStart(jsonOps, resolved.materializedProfile())
				.getOrThrow(problems -> new IllegalStateException("Could not encode the materialised box profile: " + problems))
				.toString();
		LevelStem stem = resolved.levelStem();
		String stemJson = LevelStem.CODEC.encodeStart(jsonOps, stem)
				.getOrThrow(problems -> new IllegalStateException("Could not encode the box level stem: " + problems))
				.toString();
		return new ProfileSnapshot(profileJson, sha256(profileJson), sha256(stemJson), stemJson);
	}

	public static String sha256(String value) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		} catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is unavailable", exception);
		}
	}
}
