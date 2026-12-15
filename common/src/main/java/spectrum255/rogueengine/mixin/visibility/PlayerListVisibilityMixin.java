package spectrum255.rogueengine.mixin.visibility;

import java.util.Set;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.dimension.BoxVisibility;

/**
 * Keeps login and view/simulation-distance management correct while boxes are hidden.
 *
 * <p>{@link PlayerList#placeNewPlayer} sends the dimension key set in the login packet; the client needs the box keys
 * present or a later transfer into a box references a dimension it never registered. {@link PlayerList#setViewDistance}
 * and {@link PlayerList#setSimulationDistance} push the new radius to every level, and a hidden box must still receive
 * it. All three are redirected to the raw table.</p>
 */
@Mixin(PlayerList.class)
public abstract class PlayerListVisibilityMixin {
	@Redirect(
		method = "placeNewPlayer",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;levelKeys()Ljava/util/Set;")
	)
	private Set<ResourceKey<Level>> rogueEngine$rawKeysForLogin(MinecraftServer server) {
		return BoxVisibility.unfilteredKeys(server);
	}

	@Redirect(
		method = "setViewDistance",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;getAllLevels()Ljava/lang/Iterable;")
	)
	private Iterable<ServerLevel> rogueEngine$rawLevelsForViewDistance(MinecraftServer server) {
		return BoxVisibility.unfilteredLevels(server);
	}

	@Redirect(
		method = "setSimulationDistance",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;getAllLevels()Ljava/lang/Iterable;")
	)
	private Iterable<ServerLevel> rogueEngine$rawLevelsForSimulationDistance(MinecraftServer server) {
		return BoxVisibility.unfilteredLevels(server);
	}
}
