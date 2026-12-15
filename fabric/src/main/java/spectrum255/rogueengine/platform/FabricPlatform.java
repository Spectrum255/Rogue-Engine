package spectrum255.rogueengine.platform;

import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.serialization.Codec;

import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.registry.DynamicRegistries;
import net.fabricmc.fabric.api.resource.v1.ResourceLoader;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.Registry;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.PreparableReloadListener;

public final class FabricPlatform implements PlatformAdapter {
	// Fabric declares a dedicated callback interface for every event instead of reusing
	// java.util.function.Consumer, so a Consumer coming from the adapter signature never passes
	// straight into register(); each one has to be wrapped in a lambda.
	@Override
	public void onServerTickEnd(Runnable hook) {
		ServerTickEvents.END_SERVER_TICK.register(server -> hook.run());
	}

	@Override
	public void onCommandRegistration(Consumer<CommandDispatcher<CommandSourceStack>> registrar) {
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, configuration) -> registrar.accept(dispatcher));
	}

	@Override
	public void onPlayerJoin(Consumer<ServerPlayer> hook) {
		ServerPlayerEvents.JOIN.register(player -> hook.accept(player));
	}

	@Override
	public void onPlayerLeave(Consumer<ServerPlayer> hook) {
		ServerPlayerEvents.LEAVE.register(player -> hook.accept(player));
	}

	@Override
	public void onPlayerRespawn(RespawnHook hook) {
		ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> hook.afterRespawn(oldPlayer, newPlayer, alive));
	}

	@Override
	public void onServerStarting(Consumer<MinecraftServer> hook) {
		ServerLifecycleEvents.SERVER_STARTING.register(server -> hook.accept(server));
	}

	@Override
	public void onServerStopping(Consumer<MinecraftServer> hook) {
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> hook.accept(server));
	}

	@Override
	public void onServerStopped(Consumer<MinecraftServer> hook) {
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> hook.accept(server));
	}

	@Override
	public void onStartDataPackReload(Consumer<MinecraftServer> hook) {
		ServerLifecycleEvents.START_DATA_PACK_RELOAD.register((server, resourceManager) -> hook.accept(server));
	}

	@Override
	public void onEndDataPackReload(BiConsumer<MinecraftServer, Boolean> hook) {
		ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resourceManager, success) -> hook.accept(server, success));
	}

	@Override
	public <T> void registerReloadableDatapackRegistry(ResourceKey<Registry<T>> key, Codec<T> codec) {
		DynamicRegistries.registerReloadable(key, codec);
	}

	@Override
	public void addServerDataReloadListener(Identifier id, PreparableReloadListener listener) {
		ResourceLoader.get(PackType.SERVER_DATA).registerReloadListener(id, listener);
	}

	@Override
	public Path configDir() {
		return FabricLoader.getInstance().getConfigDir();
	}

	// fabric-loader 0.20.1 exposes no class -> mod-id helper (getModIdFromClass is absent from the FabricLoader
	// interface), so attribution is reconstructed from the class's CodeSource: a mod's classes are defined from one of
	// that mod's root paths (its jar, or a dev classes directory), so matching the code-source location against every
	// loaded ModContainer's root paths recovers the real mod id. Anything that cannot be pinned to a root returns null,
	// which AccessAttribution/IsolationPolicy treat as unattributable and deny hidden dimensions - the safe direction
	// under deny-by-default. Vanilla and this mod never reach here; they are classified by package prefix upstream.
	@Override
	public String modIdFromClass(Class<?> owner) {
		if (owner == null) {
			return null;
		}
		CodeSource source = owner.getProtectionDomain() == null ? null : owner.getProtectionDomain().getCodeSource();
		if (source == null || source.getLocation() == null) {
			return null;
		}
		Path classRoot = toPath(source.getLocation());
		if (classRoot == null) {
			return null;
		}
		for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
			String id = mod.getMetadata().getId();
			if (id.equals("fabricloader") || id.equals("minecraft") || id.equals("java")) {
				continue;
			}
			for (Path root : mod.getRootPaths()) {
				Path abs = root.toAbsolutePath().normalize();
				// Fabric reports a virtual "/" root for nested/loose dev jars; a bare filesystem root is a prefix of
				// every absolute path on the same drive, so matching it would misattribute an unrelated class to that
				// mod. Such a caller can only be pinned as unattributable (the deny-safe direction), never guessed.
				if (abs.getRoot() != null && abs.getRoot().equals(abs)) {
					continue;
				}
				if (abs.equals(classRoot) || classRoot.startsWith(abs)) {
					return id;
				}
			}
		}
		return null;
	}

	/**
	 * Best-effort decode of a code-source {@link URL} (possibly a {@code jar:} or {@code file:} form, possibly with
	 * spaces) into an absolute filesystem path so it can be compared against a {@link ModContainer#getRootPaths()}
	 * root. Returns {@code null} when the location does not describe a local file.
	 */
	private static Path toPath(URL location) {
		String s = location.toString();
		if (s.startsWith("jar:")) {
			s = s.substring("jar:".length());
		}
		int bang = s.indexOf("!/");
		if (bang >= 0) {
			s = s.substring(0, bang);
		}
		if (!s.startsWith("file:")) {
			return null;
		}
		s = s.substring("file:".length());
		if (s.startsWith("//")) {
			s = s.substring(2);
		}
		s = URLDecoder.decode(s, StandardCharsets.UTF_8);
		if (s.length() >= 3 && s.charAt(0) == '/' && Character.isLetter(s.charAt(1)) && s.charAt(2) == ':') {
			s = s.substring(1);
		}
		try {
			return Paths.get(s).toAbsolutePath().normalize();
		} catch (InvalidPathException invalid) {
			return null;
		}
	}
}
