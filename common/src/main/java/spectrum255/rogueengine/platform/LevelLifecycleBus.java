package spectrum255.rogueengine.platform;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/**
 * Loader neutral level load/unload notifications. Replaces the Fabric {@code ServerLevelEvents}
 * fires that {@code DimensionService} used to trigger by hand, so the same source can compile
 * against a loader that has no equivalent event type. Listeners are handed a cancellable
 * subscription because the bus lives for the whole JVM and an integrated server can be started
 * many times per session.
 */
public final class LevelLifecycleBus {
	private static final List<BiConsumer<MinecraftServer, ServerLevel>> LOAD = new CopyOnWriteArrayList<>();
	private static final List<BiConsumer<MinecraftServer, ServerLevel>> UNLOAD = new CopyOnWriteArrayList<>();

	private LevelLifecycleBus() {
	}

	public static Subscription onLevelLoad(BiConsumer<MinecraftServer, ServerLevel> listener) {
		return subscribe(LOAD, listener);
	}

	public static Subscription onLevelUnload(BiConsumer<MinecraftServer, ServerLevel> listener) {
		return subscribe(UNLOAD, listener);
	}

	public static void fireLoad(MinecraftServer server, ServerLevel level) {
		for (BiConsumer<MinecraftServer, ServerLevel> listener : LOAD) {
			listener.accept(server, level);
		}
	}

	public static void fireUnload(MinecraftServer server, ServerLevel level) {
		for (BiConsumer<MinecraftServer, ServerLevel> listener : UNLOAD) {
			listener.accept(server, level);
		}
	}

	private static Subscription subscribe(List<BiConsumer<MinecraftServer, ServerLevel>> listeners,
			BiConsumer<MinecraftServer, ServerLevel> listener) {
		listeners.add(listener);
		return () -> listeners.remove(listener);
	}

	@FunctionalInterface
	public interface Subscription {
		void cancel();
	}
}
