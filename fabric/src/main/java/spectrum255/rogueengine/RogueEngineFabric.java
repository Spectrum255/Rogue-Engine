package spectrum255.rogueengine;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;

import spectrum255.rogueengine.platform.FabricPlatform;
import spectrum255.rogueengine.platform.LevelLifecycleBus;

public class RogueEngineFabric implements ModInitializer {
	@Override
	public void onInitialize() {
		bridgeLevelEvents();
		RogueEngine.init(new FabricPlatform());
	}

	/**
	 * The shared code fires the neutral bus, but {@code ServerLevelEvents} is public Fabric API that
	 * other mods rely on to see dynamically created levels. Bridge the bus back onto it once per mod
	 * load, so neutrality does not silently drop that contract.
	 */
	static void bridgeLevelEvents() {
		LevelLifecycleBus.onLevelLoad((server, level) -> ServerLevelEvents.LOAD.invoker().onLevelLoad(server, level));
		LevelLifecycleBus.onLevelUnload((server, level) -> ServerLevelEvents.UNLOAD.invoker().onLevelUnload(server, level));
	}
}
