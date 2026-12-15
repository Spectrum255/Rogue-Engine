package spectrum255.rogueengine.profile;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import com.mojang.serialization.JsonOps;

import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimplePreparableReloadListener;
import net.minecraft.util.profiling.ProfilerFiller;

import spectrum255.rogueengine.RogueEngine;

public final class DataPackReloadListener extends SimplePreparableReloadListener<EngineSettings> {
	private static final Identifier SETTINGS_ID = RogueEngine.id("engine.json");
	private final AtomicReference<EngineSettings> current = new AtomicReference<>(EngineSettings.DEFAULT);

	public static DataPackReloadListener register() {
		DataPackReloadListener listener = new DataPackReloadListener();
		RogueEngine.platform().addServerDataReloadListener(RogueEngine.id("engine_settings"), listener);
		return listener;
	}

	@Override
	protected EngineSettings prepare(ResourceManager resourceManager, ProfilerFiller profiler) {
		Optional<Resource> settings = resourceManager.getResource(SETTINGS_ID);
		if (settings.isEmpty()) {
			return EngineSettings.DEFAULT;
		}
		String json;
		try {
			json = settings.get().readAllAsString();
		} catch (IOException exception) {
			// A file the server could not read says nothing about what the operator wrote in it, and the two answers
			// send them to different places: one is a disk or a half-copied pack, the other is a key in the document.
			throw new IllegalStateException("Could not read " + SETTINGS_ID + ": " + exception, exception);
		}
		try {
			JsonElement element = JsonParser.parseString(json);
			return EngineSettings.CODEC.parse(JsonOps.INSTANCE, element).getOrThrow();
		} catch (Exception exception) {
			// The reason is repeated in the message because a failed reload is usually seen as one log line, and the
			// refusal that EngineSettings builds now names the key that moved.
			throw new IllegalStateException("Invalid Rogue Engine settings: " + SETTINGS_ID + ": "
					+ exception.getMessage(), exception);
		}
	}

	@Override
	protected void apply(EngineSettings prepared, ResourceManager resourceManager, ProfilerFiller profiler) {
		current.set(prepared);
		// Push the reloaded isolation posture (enabled flag, whitelist, operator-declared hidden keys) into the
		// policy synchronously with the settings swap so the mixin sees a coherent view. The box half of the hidden
		// set is refreshed separately (on box open/unload and after reload) because it needs a live server.
		spectrum255.rogueengine.dimension.IsolationPolicy.updateConfig(prepared);
		// The registries every frozen profile was decoded against are being replaced with this reload, so the memoized
		// profiles now point at holders from the pack that is going away. Dropping the table is cheap; a stale one is
		// not, because it would hand a box a profile resolving against data the new pack may no longer contain.
		spectrum255.rogueengine.instance.BoxDefinition.invalidateProfileCache();
	}

	public EngineSettings current() {
		return current.get();
	}

	@Override
	public String getName() {
		return "Rogue Engine settings";
	}
}
