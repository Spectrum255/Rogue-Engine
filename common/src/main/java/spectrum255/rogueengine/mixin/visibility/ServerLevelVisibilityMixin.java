package spectrum255.rogueengine.mixin.visibility;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import spectrum255.rogueengine.dimension.BoxVisibility;

/**
 * Keeps cross-dimension entity lookup working while boxes are hidden from the enumeration.
 * {@link ServerLevel#getEntityInAnyDimension} walks {@code getServer().getAllLevels()} to find a player or entity in
 * whichever dimension holds it; if that scan were filtered, a hidden box would become unreachable to vanilla lookup
 * (endertpearl-style targeting, follow-a-player). Redirected to the raw table so the search still covers box interiors.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelVisibilityMixin {
	@Redirect(
		method = "getEntityInAnyDimension",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;getAllLevels()Ljava/lang/Iterable;")
	)
	private Iterable<ServerLevel> rogueEngine$rawLevelsForAnyDimension(MinecraftServer server) {
		return BoxVisibility.unfilteredLevels(server);
	}
}
