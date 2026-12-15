package spectrum255.rogueengine.mixin.visibility;

import java.util.Set;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.dimension.BoxVisibility;
import spectrum255.rogueengine.dimension.IsolationPolicy;

/**
 * C4 hidden-enumeration hooks on the server's two whole-world accessors. When {@link BoxVisibility} is inactive (the
 * default) the head injections leave the vanilla return untouched and every redirect hands back
 * the raw level table, so the whole mixin set is behaviour-neutral; it only starts to matter for an opt-in box profile
 * that selects {@code visibility: hidden}.
 *
 * <p>{@link MinecraftServer#getAllLevels()} and {@link MinecraftServer#levelKeys()} are filtered so a third-party scan
 * stops counting box interiors. Every structural or behavioural caller inside the server that must still see the boxes
 * is redirected back to the raw table: without those redirects the server would stop ticking, saving, closing,
 * distance-managing or respawn-placing its own dimensions.</p>
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerVisibilityMixin {
	private static final String GET_ALL_LEVELS = "Lnet/minecraft/server/MinecraftServer;getAllLevels()Ljava/lang/Iterable;";

	@Inject(method = "getAllLevels", at = @At("HEAD"), cancellable = true)
	private void rogueEngine$hideBoxLevels(CallbackInfoReturnable<Iterable<ServerLevel>> callback) {
		// When caller-attribute isolation is on it becomes the sole authority for these two enumerations, so profile
		// visibility defers here; the isolation mixin already returns a superset-correct view (boxes visible to
		// trusted callers, hidden from the rest). With isolation off this method is byte-for-byte the old behaviour.
		if (IsolationPolicy.isActive()) {
			return;
		}
		Iterable<ServerLevel> filtered = BoxVisibility.filteredLevels();
		if (filtered != null) {
			callback.setReturnValue(filtered);
		}
	}

	@Inject(method = "levelKeys", at = @At("HEAD"), cancellable = true)
	private void rogueEngine$hideBoxKeys(CallbackInfoReturnable<Set<ResourceKey<Level>>> callback) {
		if (IsolationPolicy.isActive()) {
			return;
		}
		Set<ResourceKey<Level>> filtered = BoxVisibility.filteredKeys();
		if (filtered != null) {
			callback.setReturnValue(filtered);
		}
	}

	@Redirect(method = "saveAllChunks", at = @At(value = "INVOKE", target = GET_ALL_LEVELS))
	private Iterable<ServerLevel> rogueEngine$rawLevelsForSave(MinecraftServer server) {
		return BoxVisibility.unfilteredLevels(server);
	}

	// stopServer calls getAllLevels three times (flush, save, close); a single redirect covers every match in the method.
	@Redirect(method = "stopServer", at = @At(value = "INVOKE", target = GET_ALL_LEVELS))
	private Iterable<ServerLevel> rogueEngine$rawLevelsForStop(MinecraftServer server) {
		return BoxVisibility.unfilteredLevels(server);
	}

	// pollTaskInternal spins on getAllLevels during blocking chunk waits; leaving it filtered would deadlock the box.
	@Redirect(method = "pollTaskInternal", at = @At(value = "INVOKE", target = GET_ALL_LEVELS))
	private Iterable<ServerLevel> rogueEngine$rawLevelsForPoll(MinecraftServer server) {
		return BoxVisibility.unfilteredLevels(server);
	}

	@Redirect(method = "tickChildren", at = @At(value = "INVOKE", target = GET_ALL_LEVELS))
	private Iterable<ServerLevel> rogueEngine$rawLevelsForTick(MinecraftServer server) {
		return BoxVisibility.unfilteredLevels(server);
	}

	@Redirect(method = "updateMobSpawningFlags", at = @At(value = "INVOKE", target = GET_ALL_LEVELS))
	private Iterable<ServerLevel> rogueEngine$rawLevelsForMobFlags(MinecraftServer server) {
		return BoxVisibility.unfilteredLevels(server);
	}

	@Redirect(method = "setAutoSave", at = @At(value = "INVOKE", target = GET_ALL_LEVELS))
	private Iterable<ServerLevel> rogueEngine$rawLevelsForSetAutoSave(MinecraftServer server) {
		return BoxVisibility.unfilteredLevels(server);
	}

	@Redirect(method = "isAutoSave", at = @At(value = "INVOKE", target = GET_ALL_LEVELS))
	private Iterable<ServerLevel> rogueEngine$rawLevelsForIsAutoSave(MinecraftServer server) {
		return BoxVisibility.unfilteredLevels(server);
	}

	// The locator-bar broadcast walks every level when a game rule changes; boxes must still receive it.
	@Redirect(method = "onGameRuleChanged", at = @At(value = "INVOKE", target = GET_ALL_LEVELS))
	private Iterable<ServerLevel> rogueEngine$rawLevelsForGameRule(MinecraftServer server) {
		return BoxVisibility.unfilteredLevels(server);
	}
}
