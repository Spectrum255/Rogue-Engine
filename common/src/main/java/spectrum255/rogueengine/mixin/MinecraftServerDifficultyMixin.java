package spectrum255.rogueengine.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.Difficulty;

import spectrum255.rogueengine.lifecycle.ServerLifecycleHooks;
import spectrum255.rogueengine.runtime.ServerRuntime;

/**
 * A box owns its level data, so the difficulty it opened with stays there no matter what the world decides
 * afterwards: {@code MinecraftServer#setDifficulty} writes the world data and re-derives the levels that read it,
 * and a box level reads its own copy. Without this hook a box whose packs and overrides never mentioned difficulty
 * would keep playing whatever the world was set to when it opened - isolation nobody asked for, and the one setting
 * a server owner expects to reach every dimension.
 *
 * <p>A box that <em>did</em> pin a difficulty, from a rule pack or from {@code instance difficulty set}, is left
 * exactly where it was. That is the feature this mod exists for, and it is why the hook re-derives per level
 * instead of simply forwarding the value.</p>
 *
 * <p>Hooked on the server method rather than on {@code /difficulty}: the pause menu, a datapack function, the
 * JSON-RPC settings endpoint and {@code server.properties} at startup all arrive through here, and a box should
 * follow the world wherever the world changed.</p>
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerDifficultyMixin {
	@Inject(method = "setDifficulty(Lnet/minecraft/world/Difficulty;Z)V", at = @At("TAIL"))
	private void followWorldDifficultyInUnpinnedBoxes(final Difficulty difficulty, final boolean ignoreLock,
			final CallbackInfo callbackInfo) {
		MinecraftServer server = (MinecraftServer) (Object) this;
		// A nullable lookup on purpose: a dedicated server sets its difficulty from server.properties before the
		// runtime exists, and no box level can be loaded that early anyway.
		ServerRuntime runtime = ServerLifecycleHooks.existing(server);
		if (runtime != null) {
			runtime.dimensions().rules().followWorldDifficulty(server);
		}
	}
}
