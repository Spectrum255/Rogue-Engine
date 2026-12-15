package spectrum255.rogueengine.platform;

import java.nio.file.Path;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.serialization.Codec;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.Registry;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.packs.resources.PreparableReloadListener;

/**
 * The only surface {@code common} may use to reach the mod loader. Signatures are frozen: the
 * NeoForge side implements them without changing this interface.
 */
public interface PlatformAdapter {
	/**
	 * Runs {@code hook} at the end of every server tick. Registration is cumulative for the JVM
	 * lifetime and cannot be withdrawn, so this is called once, at mod init, by ServerLifecycleHooks.
	 * Per-world work goes through ServerRuntime.tickEnd instead: a service that registered itself here would
	 * outlive its server and keep that server and its levels reachable.
	 */
	void onServerTickEnd(Runnable hook);

	void onCommandRegistration(Consumer<CommandDispatcher<CommandSourceStack>> registrar);

	void onPlayerJoin(Consumer<ServerPlayer> hook);

	void onPlayerLeave(Consumer<ServerPlayer> hook);

	/**
	 * Fires after a respawn has produced a new {@code ServerPlayer}. The two loaders do not agree
	 * on the exact timing (Fabric fires after the player is in the world, NeoForge's
	 * {@code PlayerEvent.Clone} fires before), which is risk 2 in the design document.
	 */
	void onPlayerRespawn(RespawnHook hook);

	void onServerStarting(Consumer<MinecraftServer> hook);

	void onServerStopping(Consumer<MinecraftServer> hook);

	void onServerStopped(Consumer<MinecraftServer> hook);

	/** Fires before a full datapack reload, paired with {@link #onEndDataPackReload}. */
	void onStartDataPackReload(Consumer<MinecraftServer> hook);

	void onEndDataPackReload(BiConsumer<MinecraftServer, Boolean> hook);

	<T> void registerReloadableDatapackRegistry(ResourceKey<Registry<T>> key, Codec<T> codec);

	/**
	 * Registers a listener for the {@code data/<namespace>/} tree of the server.
	 *
	 * <p>Registration timing differs between loaders and must be absorbed inside the
	 * implementation: Fabric registers once and forgets, while NeoForge re-fires its
	 * {@code AddServerReloadListenersEvent} on every reload, so that adapter has to keep the
	 * pairs and re-add them. Do not "simplify" this by assuming one registration is enough.
	 */
	void addServerDataReloadListener(Identifier id, PreparableReloadListener listener);

	Path configDir();

	/**
	 * Best-effort mod identity for a class, consulted only when access isolation is on and the immediate
	 * caller of a server dimension accessor is foreign code. Vanilla ({@code net.minecraft.*}) and this mod
	 * ({@code spectrum255.rogueengine.*}) callers are classified by package before this is ever reached, so it
	 * runs only for third-party classes. A {@code null} answer means "unattributable", which the isolation
	 * posture treats as an untrusted caller for hidden dimensions (deny-by-default).
	 *
	 * <p>This method extends the interface without touching the frozen existing signatures.</p>
	 */
	String modIdFromClass(Class<?> owner);

	@FunctionalInterface
	interface RespawnHook {
		void afterRespawn(ServerPlayer oldPlayer, ServerPlayer newPlayer, boolean alive);
	}
}
