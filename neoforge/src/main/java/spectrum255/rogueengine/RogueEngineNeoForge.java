package spectrum255.rogueengine;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.LevelEvent;

import spectrum255.rogueengine.platform.LevelLifecycleBus;
import spectrum255.rogueengine.platform.NeoForgePlatform;

@Mod(RogueEngine.MOD_ID)
public class RogueEngineNeoForge {
	public RogueEngineNeoForge(IEventBus modEventBus) {
		bridgeLevelEvents();
		RogueEngine.init(new NeoForgePlatform(modEventBus));
	}

	/**
	 * The shared code fires the neutral {@link LevelLifecycleBus} when a box dimension opens and closes, but on
	 * NeoForge mods listen for {@link LevelEvent.Load} and {@link LevelEvent.Unload} on the game bus, and a level
	 * this mod builds by hand never reaches them. Bridging the bus onto those events is what makes a third party's
	 * dimension handler see a box at all, exactly as it already does on Fabric.
	 *
	 * <p>Four contracts hold this together and are easy to break by "tidying":</p>
	 * <ol>
	 *   <li><b>Only box dimensions travel this bus.</b> {@link LevelLifecycleBus} is fired solely from
	 *       {@code DimensionService}, so no {@code isBox} guard belongs here - the bus already carries nothing
	 *       else, and adding a filter would misroute the plain {@code fireLoad(null, null)} used in offline tests.</li>
	 *   <li><b>Register once, live for the JVM.</b> An integrated server starts many times per session while the
	 *       bus is static and lives for the JVM lifetime; the listener is added exactly here, in the mod
	 *       constructor, mirroring {@code RogueEngineFabric.bridgeLevelEvents()}.</li>
	 *   <li><b>Order is the bus's.</b> Load fires after the level is usable, Unload before {@code close()}; this
	 *       bridge only forwards, it does not reorder.</li>
	 *   <li><b>Never post twice.</b> This code does not subscribe to NeoForge's own {@code LevelEvent}; the vanilla
	 *       patch already posts Load/Unload for ordinary levels. A box level is created outside that patch, so the
	 *       one this bridge posts is its only one - and the shutdown Unload the patch sends for it is mutually
	 *       exclusive with the {@code unload()} path.</li>
	 * </ol>
	 */
	static void bridgeLevelEvents() {
		LevelLifecycleBus.onLevelLoad((server, level) -> NeoForge.EVENT_BUS.post(new LevelEvent.Load(level)));
		LevelLifecycleBus.onLevelUnload((server, level) -> NeoForge.EVENT_BUS.post(new LevelEvent.Unload(level)));
	}
}
