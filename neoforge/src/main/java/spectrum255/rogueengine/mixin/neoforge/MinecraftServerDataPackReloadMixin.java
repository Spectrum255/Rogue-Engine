package spectrum255.rogueengine.mixin.neoforge;

import java.util.Collection;
import java.util.concurrent.CompletableFuture;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.MinecraftServer;

import spectrum255.rogueengine.platform.NeoForgePlatform;

/**
 * NeoForge 26.3 exposes no datapack reload boundary event carrying a success flag, so the two points
 * Fabric API hands out are taken from {@code reloadResources} directly: HEAD for the start, and the
 * completion of the returned future for the end. That keeps {@code ServerRuntime.isReloading()}
 * guarding exactly the same window on both loaders instead of leaving it stuck open after a throw.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerDataPackReloadMixin {
	@Inject(method = "reloadResources", at = @At("HEAD"))
	private void fireRogueEngineReloadStart(Collection<String> selectedPacks,
			CallbackInfoReturnable<CompletableFuture<Void>> info) {
		NeoForgePlatform.fireReloadStart((MinecraftServer) (Object) this);
	}

	@Inject(method = "reloadResources", at = @At("RETURN"))
	private void fireRogueEngineReloadEnd(Collection<String> selectedPacks,
			CallbackInfoReturnable<CompletableFuture<Void>> info) {
		MinecraftServer server = (MinecraftServer) (Object) this;
		info.getReturnValue().whenComplete((ignored, failure) -> NeoForgePlatform.fireReloadEnd(server, failure == null));
	}
}
