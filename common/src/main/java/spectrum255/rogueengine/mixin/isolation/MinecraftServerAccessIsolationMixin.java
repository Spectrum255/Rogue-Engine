package spectrum255.rogueengine.mixin.isolation;

import java.util.Set;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.dimension.AccessAttribution;
import spectrum255.rogueengine.dimension.IsolationPolicy;

/**
 * Caller-attribute access isolation (design B+C) on the three {@link MinecraftServer} whole-dimension accessors.
 * This is a separate mixin set from {@code rogueengine-visibility} on purpose: visibility hides box interiors from an
 * opt-in <i>profile</i> regardless of who asks, while isolation hides the whole hidden set from <i>untrusted callers</i>
 * once an operator turns {@code access_isolation_enabled} on. When the policy is off every handler returns immediately,
 * so the set is behaviour-neutral; when it is on it is the sole authority for these two enumerations, and
 * {@code MinecraftServerVisibilityMixin} defers (guarded by {@link IsolationPolicy#isActive()}).
 *
 * <p>{@link MinecraftServer#getLevel(ResourceKey)} resolves to {@code null} for a hidden key requested by a
 * non-whitelisted caller, severing the most common "resolve a dimension then mount onto it" chain.
 * {@link MinecraftServer#getAllLevels()} and {@link MinecraftServer#levelKeys()} return a filtered view to the same
 * callers so scanners and enumeration-based networks never see a box. A whitelisted, vanilla, or this-mod caller is
 * passed through untouched, which is what keeps the server's own plumbing and our teleport/restore paths intact the
 * instant isolation is enabled.</p>
 *
 * <p>The caller is classified via {@link AccessAttribution#callerToken()} before any further {@link MinecraftServer}
 * call. {@code callerToken()} skips the transplanted {@code handler$} frame this injection creates so it anchors on the
 * real accessor and reads the true immediate caller above it. Every decision reduces to a cached-set lookup plus
 * (only for a hidden key) a stack walk, so the hot non-hidden path stays cheap.</p>
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerAccessIsolationMixin {
	@Inject(method = "getLevel", at = @At("HEAD"), cancellable = true)
	private void rogueEngine$isolateGetLevel(ResourceKey<Level> key, CallbackInfoReturnable<ServerLevel> callback) {
		if (!IsolationPolicy.isActive()) {
			return;
		}
		// getLevel already returns null for an unknown key, so hiding a box as null is indistinguishable from a
		// legitimately-absent dimension: no exception, no special-casing needed downstream.
		if (IsolationPolicy.denies(key, AccessAttribution.callerToken())) {
			callback.setReturnValue(null);
		}
	}

	@Inject(method = "getAllLevels", at = @At("HEAD"), cancellable = true)
	private void rogueEngine$isolateGetAllLevels(CallbackInfoReturnable<Iterable<ServerLevel>> callback) {
		if (!IsolationPolicy.isActive()) {
			return;
		}
		// Capture the token first: visibleLevels() itself walks the level map, but not through a MinecraftServer
		// accessor, so ordering only matters for keeping the accessor frame on top during attribution.
		String caller = AccessAttribution.callerToken();
		if (!IsolationPolicy.allowsCaller(caller)) {
			MinecraftServer self = (MinecraftServer) (Object) this;
			callback.setReturnValue(IsolationPolicy.visibleLevels(self));
		}
	}

	@Inject(method = "levelKeys", at = @At("HEAD"), cancellable = true)
	private void rogueEngine$isolateLevelKeys(CallbackInfoReturnable<Set<ResourceKey<Level>>> callback) {
		if (!IsolationPolicy.isActive()) {
			return;
		}
		String caller = AccessAttribution.callerToken();
		if (!IsolationPolicy.allowsCaller(caller)) {
			MinecraftServer self = (MinecraftServer) (Object) this;
			callback.setReturnValue(IsolationPolicy.visibleKeys(self));
		}
	}
}
