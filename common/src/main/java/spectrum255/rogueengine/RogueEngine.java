package spectrum255.rogueengine;

import net.minecraft.resources.Identifier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import spectrum255.rogueengine.command.RogueEngineCommands;
import spectrum255.rogueengine.lifecycle.ServerLifecycleHooks;
import spectrum255.rogueengine.map.MapPoolCatalog;
import spectrum255.rogueengine.map.MapSceneCatalog;
import spectrum255.rogueengine.map.prebuilt.PrebuiltScheduler;
import spectrum255.rogueengine.platform.ConfigLayout;
import spectrum255.rogueengine.platform.PlatformAdapter;
import spectrum255.rogueengine.profile.DataPackReloadListener;
import spectrum255.rogueengine.profile.FamilyRoleCatalog;
import spectrum255.rogueengine.profile.ProfileCatalog;
import spectrum255.rogueengine.profile.RulePackCatalog;
import spectrum255.rogueengine.profile.WorldGenTemplateCatalog;

public final class RogueEngine {
	public static final String MOD_ID = "rogueengine";

	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	// Written on the loader thread and read from the server, tick and suggestion threads.
	private static volatile PlatformAdapter platform;

	private RogueEngine() {
	}

	public static void init(PlatformAdapter adapter) {
		attach(adapter);
		// Before anything reads the layout: the authoring folders exist from the first load, so a save area or a
		// prebuilt source can be dropped in without running a command first.
		ConfigLayout.createFolders();
		ProfileCatalog.register();
		WorldGenTemplateCatalog.register();
		RulePackCatalog.register();
		FamilyRoleCatalog.register();
		MapSceneCatalog.register();
		MapPoolCatalog.register();
		DataPackReloadListener settings = DataPackReloadListener.register();
		ServerLifecycleHooks.register(settings);
		RogueEngineCommands.register();
		// The instance level prebuilt cache is independent of any world, so start filling it right away:
		// imported source areas are queued here, and the data fixer gate keeps the worker idle until
		// vanilla has bootstrapped. Declared scenes are added later, once the data packs are loaded.
		PrebuiltScheduler.startAtModLoad();
		LOGGER.info("Rogue Engine server initializing");
	}

	public static PlatformAdapter platform() {
		PlatformAdapter adapter = platform;
		if (adapter == null) {
			throw new IllegalStateException("Rogue Engine platform adapter is not initialised");
		}
		return adapter;
	}

	/**
	 * Internal seam used by {@link #init} and by tests. Calling it twice replaces the adapter,
	 * which is why {@code init} must not be reached from unit tests.
	 */
	static void attach(PlatformAdapter adapter) {
		platform = adapter;
	}

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
	}
}
