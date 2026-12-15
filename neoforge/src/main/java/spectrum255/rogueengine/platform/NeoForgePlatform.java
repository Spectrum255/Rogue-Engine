package spectrum255.rogueengine.platform;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.serialization.Codec;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.packs.resources.PreparableReloadListener;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.AddServerReloadListenersEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.registries.NewDatapackRegistryEvent;
import net.neoforged.neoforge.registries.RegisterEvent;
import net.neoforged.neoforge.resource.ListenerKey;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.worldgen.BoundedDensityFunction;
import spectrum255.rogueengine.worldgen.BoundedNoiseGenerator;
import spectrum255.rogueengine.worldgen.CentralIslandDensityFunction;
import spectrum255.rogueengine.worldgen.CentralIslandGenerator;

/**
 * Maps the frozen PlatformAdapter surface onto NeoForge 26.3.
 *
 * <p>Two shapes differ from Fabric and are absorbed here instead of leaking into {@code common}:
 * NeoForge hands the server to lifecycle events rather than taking a callback per event type, and it
 * has no reload-completion event, so those two hooks are fed by {@code MinecraftServerDataPackReloadMixin}.
 */
public final class NeoForgePlatform implements PlatformAdapter {
	// Populated by onStartDataPackReload / onEndDataPackReload and fired from the reload Mixin.
	private static final List<Consumer<MinecraftServer>> RELOAD_START = new CopyOnWriteArrayList<>();
	private static final List<BiConsumer<MinecraftServer, Boolean>> RELOAD_END = new CopyOnWriteArrayList<>();

	private final IEventBus modBus;
	private final List<ListenerEntry> pendingListeners = new CopyOnWriteArrayList<>();

	public NeoForgePlatform(IEventBus modBus) {
		this.modBus = modBus;
		// AddServerReloadListenersEvent fires on every reload, so registrations have to be replayed
		// rather than remembered once the way Fabric's ResourceLoader does it.
		NeoForge.EVENT_BUS.addListener(this::replayServerReloadListeners);
		// The Fabric module registers these codecs from a Mixin on BuiltInRegistries.createContents, which
		// lives in rogueengine-fabric.mixins.json and is not loaded here. NeoForge freezes its registries
		// before mod constructors run, so RegisterEvent is the only legal hook for them.
		modBus.addListener(this::registerWorldGenCodecs);
	}

	private void registerWorldGenCodecs(RegisterEvent event) {
		ResourceKey<? extends Registry<?>> registryKey = event.getRegistryKey();
		if (registryKey.equals(Registries.CHUNK_GENERATOR)) {
			event.register(Registries.CHUNK_GENERATOR, RogueEngine.id("bounded_noise"), () -> BoundedNoiseGenerator.CODEC);
			event.register(Registries.CHUNK_GENERATOR, RogueEngine.id("central_island"), () -> CentralIslandGenerator.CODEC);
		} else if (registryKey.equals(Registries.DENSITY_FUNCTION_TYPE)) {
			event.register(Registries.DENSITY_FUNCTION_TYPE, RogueEngine.id("bounded_density"),
					() -> BoundedDensityFunction.CODEC);
			event.register(Registries.DENSITY_FUNCTION_TYPE, RogueEngine.id("central_island_density"),
					() -> CentralIslandDensityFunction.CODEC);
		}
	}

	@Override
	public void onServerTickEnd(Runnable hook) {
		NeoForge.EVENT_BUS.addListener((ServerTickEvent.Post event) -> hook.run());
	}

	@Override
	public void onCommandRegistration(Consumer<CommandDispatcher<CommandSourceStack>> registrar) {
		NeoForge.EVENT_BUS.addListener((RegisterCommandsEvent event) -> registrar.accept(event.getDispatcher()));
	}

	@Override
	public void onPlayerJoin(Consumer<ServerPlayer> hook) {
		NeoForge.EVENT_BUS.addListener((PlayerEvent.PlayerLoggedInEvent event) -> acceptIfServerPlayer(event.getEntity(), hook));
	}

	@Override
	public void onPlayerLeave(Consumer<ServerPlayer> hook) {
		NeoForge.EVENT_BUS.addListener((PlayerEvent.PlayerLoggedOutEvent event) -> acceptIfServerPlayer(event.getEntity(), hook));
	}

	@Override
	public void onPlayerRespawn(RespawnHook hook) {
		NeoForge.EVENT_BUS.addListener((PlayerEvent.Clone event) -> {
			// Clone carries Player, while the adapter contract is ServerPlayer. A dedicated server only
			// ever produces ServerPlayer, so anything else means we are on the client side.
			if (event.getEntity() instanceof ServerPlayer newPlayer
					&& event.getOriginal() instanceof ServerPlayer oldPlayer) {
				hook.afterRespawn(oldPlayer, newPlayer, !event.isWasDeath());
			}
		});
	}

	@Override
	public void onServerStarting(Consumer<MinecraftServer> hook) {
		// Must be AboutToStart, not Starting. NeoForge fires Starting only after loadLevel/createLevels
		// have run, but our Mixin restores box dimensions at createLevels TAIL, so the runtime has to exist
		// before that. AboutToStart is the point that matches Fabric's SERVER_STARTING semantics.
		NeoForge.EVENT_BUS.addListener((ServerAboutToStartEvent event) -> hook.accept(event.getServer()));
	}

	@Override
	public void onServerStopping(Consumer<MinecraftServer> hook) {
		NeoForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> hook.accept(event.getServer()));
	}

	@Override
	public void onServerStopped(Consumer<MinecraftServer> hook) {
		NeoForge.EVENT_BUS.addListener((ServerStoppedEvent event) -> hook.accept(event.getServer()));
	}

	@Override
	public void onStartDataPackReload(Consumer<MinecraftServer> hook) {
		RELOAD_START.add(hook);
	}

	@Override
	public void onEndDataPackReload(BiConsumer<MinecraftServer, Boolean> hook) {
		RELOAD_END.add(hook);
	}

	@Override
	public <T> void registerReloadableDatapackRegistry(ResourceKey<Registry<T>> key, Codec<T> codec) {
		modBus.addListener((NewDatapackRegistryEvent event) -> event.reloadableRegistry(key, codec));
	}

	@Override
	public void addServerDataReloadListener(Identifier id, PreparableReloadListener listener) {
		pendingListeners.add(new ListenerEntry(castKey(ListenerKey.create(id)), listener));
	}

	@Override
	public Path configDir() {
		return FMLPaths.CONFIGDIR.get();
	}

	@Override
	public String modIdFromClass(Class<?> owner) {
		// Best-effort NeoForge caller attribution. A mod that ships a real module-info runs as a named JPMS module
		// whose name we can match against the exempt list; the majority of NeoForge mods load from the unnamed module
		// and yield null here. That null is the safe direction: AccessAttribution/IsolationPolicy treat an
		// unattributable foreign caller as not-whitelisted and deny it hidden dimensions (deny-by-default), so a
		// mod-id whitelist entry only has to be honoured for mods that expose a named module. Making the unnamed
		// case reliable would need a loader-internal class-ownership API, deliberately avoided; see the design note
		// and the honest-boundary section of the datapack authoring guide.
		if (owner == null) {
			return null;
		}
		Module module = owner.getModule();
		return module.isNamed() ? module.getName() : null;
	}

	@SuppressWarnings("unchecked")
	private static ListenerKey<PreparableReloadListener> castKey(ListenerKey<?> key) {
		return (ListenerKey<PreparableReloadListener>) key;
	}

	private void replayServerReloadListeners(AddServerReloadListenersEvent event) {
		for (ListenerEntry entry : pendingListeners) {
			event.addRetainedListener(entry.key(), entry.listener());
		}
	}

	private static void acceptIfServerPlayer(net.minecraft.world.entity.player.Player player, Consumer<ServerPlayer> hook) {
		if (player instanceof ServerPlayer serverPlayer) {
			hook.accept(serverPlayer);
		}
	}

	/** Only {@code MinecraftServerDataPackReloadMixin} should call these two. */
	public static void fireReloadStart(MinecraftServer server) {
		for (Consumer<MinecraftServer> hook : RELOAD_START) {
			hook.accept(server);
		}
	}

	public static void fireReloadEnd(MinecraftServer server, boolean success) {
		for (BiConsumer<MinecraftServer, Boolean> hook : RELOAD_END) {
			hook.accept(server, success);
		}
	}

	private record ListenerEntry(ListenerKey<PreparableReloadListener> key, PreparableReloadListener listener) {
	}
}
