package spectrum255.rogueengine.mixin;

import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.gamerules.GameRules;

import spectrum255.rogueengine.dimension.BoxRuleReentry;
import spectrum255.rogueengine.dimension.BoxRuleViews;

@Mixin(ServerLevel.class)
public abstract class ServerLevelRuleMixin {
	@Inject(method = "getGameRules", at = @At("HEAD"), cancellable = true)
	private void useBoxGameRules(CallbackInfoReturnable<GameRules> callbackInfo) {
		ServerLevel level = (ServerLevel) (Object) this;
		BoxRuleViews.viewFor(level.dimension()).ifPresent(callbackInfo::setReturnValue);
	}

	/**
	 * The place an entity becomes part of a level, whichever way it got there. 26.3 has more than one door: the
	 * natural paths run through {@code addFreshEntity}, {@code /summon} reaches
	 * {@code tryAddFreshEntityWithPassengers} rather than going through it, and a player's dimension change goes
	 * through {@code addDuringTeleport}. Overlap is harmless because applying is
	 * {@code addOrUpdateTransientModifier} and rollback is a removal by id.
	 *
	 * <p>A player also arrives without teleporting: {@code PlayerList.placeNewPlayer} hands the joining or
	 * relogging player to {@code addNewPlayer} and {@code PlayerList.respawn} hands the new entity to
	 * {@code addRespawnedPlayer}, and both reach the private {@code addPlayer}, which goes straight to
	 * {@code PersistentEntitySectionManager.addNewEntity} - measured on 26.3 with {@code javap -c}. Neither passes
	 * an {@code Entity} parameter through a hooked method, so they need their own injections. The respawn case is
	 * the one a player notices: modifiers are transient, so a death inside a box would otherwise come back with
	 * the box's attribute entries gone while every other part of the box still behaves as if they were on.
	 *
	 * <p>One injection per target rather than a list, and each one names its own return type. A single
	 * {@code @Inject} over three method strings shares one {@code require} budget, so a target that stops matching
	 * leaves the others counted as satisfied and the hook goes quiet - measured on 26.3, where the list form
	 * applied to none of the three and the split form applies to all of them.</p>
	 */
	@Inject(method = "addFreshEntity(Lnet/minecraft/world/entity/Entity;)Z", at = @At("TAIL"))
	private void applyBoxEntityRules(Entity entity, CallbackInfoReturnable<Boolean> callbackInfo) {
		apply(entity);
	}

	@Inject(method = "tryAddFreshEntityWithPassengers(Lnet/minecraft/world/entity/Entity;)Z", at = @At("TAIL"))
	private void applyBoxEntityRulesOnSummon(Entity entity, CallbackInfoReturnable<Boolean> callbackInfo) {
		apply(entity);
	}

	@Inject(method = "addDuringTeleport(Lnet/minecraft/world/entity/Entity;)V", at = @At("TAIL"))
	private void applyBoxEntityRulesOnTeleport(Entity entity, CallbackInfo callbackInfo) {
		apply(entity);
	}

	@Inject(method = "addNewPlayer(Lnet/minecraft/server/level/ServerPlayer;)V", at = @At("TAIL"))
	private void applyBoxEntityRulesOnJoin(ServerPlayer player, CallbackInfo callbackInfo) {
		apply(player);
	}

	@Inject(method = "addRespawnedPlayer(Lnet/minecraft/server/level/ServerPlayer;)V", at = @At("TAIL"))
	private void applyBoxEntityRulesOnRespawn(ServerPlayer player, CallbackInfo callbackInfo) {
		apply(player);
	}

	private void apply(Entity entity) {
		BoxRuleReentry.apply((ServerLevel) (Object) this, entity);
	}

	/**
	 * Entities that come back from disk instead of being created, which is the sixth way something ends up inside a
	 * box. The stored-chunk drain that {@code PersistentEntitySectionManagerRuleMixin} covers is the seventh, and it
	 * never reaches this class at all.
	 *
	 * <p>Chunk load hands the entities straight to the section manager, and the manager runs them in with
	 * {@code loaded = true}, so {@code LevelCallback#onCreated} is skipped for them by design. Nothing else would
	 * ever put the box's entries back on a mob whose chunk was unloaded and loaded again: the modifiers are
	 * transient, so the saved entity carries none, and a box that tunes {@code generic.movement_speed} would
	 * quietly stop applying to anything that wandered out of view and back. A redirect rather than an inject,
	 * because the stream is consumed by the call it is passed to - the entities have to be held on this side of it
	 * to be seen afterwards.</p>
	 *
	 * <p>Not roots only, corrected against {@code EntityType#loadEntitiesRecursive} on 26.3: the loader hands its
	 * post-load consumer down to {@code loadEntityRecursive}, which runs it on every entity it builds, so a rider is
	 * in the stream next to the mount it is afterwards re-attached to. A pair seen twice is harmless for the same
	 * reason a re-entry is: applying is {@code addOrUpdateTransientModifier}.</p>
	 */
	@Redirect(method = "addLegacyChunkEntities(Ljava/util/stream/Stream;)V", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/world/level/entity/PersistentEntitySectionManager;addLegacyChunkEntities(Ljava/util/stream/Stream;)V"))
	private void applyBoxEntityRulesOnLegacyChunkLoad(PersistentEntitySectionManager<Entity> manager,
			Stream<Entity> loaded) {
		onChunkEntities(loaded, manager::addLegacyChunkEntities);
	}

	/** The same re-entry for the chunk-status path, which fills a chunk during worldgen rather than from disk. */
	@Redirect(method = "addWorldGenChunkEntities(Ljava/util/stream/Stream;)V", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/world/level/entity/PersistentEntitySectionManager;addWorldGenChunkEntities(Ljava/util/stream/Stream;)V"))
	private void applyBoxEntityRulesOnWorldGenChunkLoad(PersistentEntitySectionManager<Entity> manager,
			Stream<Entity> loaded) {
		onChunkEntities(loaded, manager::addWorldGenChunkEntities);
	}

	private void onChunkEntities(Stream<Entity> loaded, Consumer<Stream<Entity>> handoff) {
		ServerLevel level = (ServerLevel) (Object) this;
		// Every world on the server pays for these two injections, so a level that is not a box is handed straight
		// back: no list, no runtime lookup, no change to what vanilla does with the stream.
		if (BoxRuleViews.viewFor(level.dimension()).isEmpty()) {
			handoff.accept(loaded);
			return;
		}
		List<Entity> entities = loaded.toList();
		handoff.accept(entities.stream());
		entities.forEach(this::apply);
	}
}
