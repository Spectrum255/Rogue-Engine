package spectrum255.rogueengine.mixin;

import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;

import spectrum255.rogueengine.dimension.BoxRuleReentry;
import spectrum255.rogueengine.dimension.BoxRuleViews;

/**
 * The seventh way an entity ends up inside a box: read back from disk when its chunk loads.
 *
 * <p>{@code PersistentEntitySectionManager#processPendingLoads} runs the entities of a stored chunk in with
 * {@code loaded = true}, so {@code LevelCallback#onCreated} is skipped for them and none of the {@code ServerLevel}
 * add doors is on their path - the level never sees them individually, only as a queue drain. Redirecting the
 * {@code Stream#forEach} that consumes them keeps the whole chunk on this side of the handoff so each one can be
 * re-filled after the manager has it. An {@code @Inject} on {@code processPendingLoads} cannot work, because the
 * entities are still in the inbox at that point, and a redirect on {@code addEntity} cannot either: that call lives
 * in the synthetic lambda method, not in the target.</p>
 *
 * <p>The level comes from the entity rather than the manager, which holds no reference to one. The stream is not
 * limited to roots: {@code EntityType#loadEntitiesRecursive} hands its post-load consumer to {@code loadEntityRecursive},
 * which runs it on every entity it builds, so a rider arrives as its own entry next to the mount it is then re-attached
 * to. Seeing a riding pair twice costs nothing, because applying is {@code addOrUpdateTransientModifier}.</p>
 */
@Mixin(PersistentEntitySectionManager.class)
public abstract class PersistentEntitySectionManagerRuleMixin<T extends EntityAccess> {
	@Redirect(method = "processPendingLoads", at = @At(value = "INVOKE",
			target = "Ljava/util/stream/Stream;forEach(Ljava/util/function/Consumer;)V"))
	private void applyBoxRulesOnStorageLoad(Stream<T> loaded, Consumer<T> adder) {
		// Every box-free server pays for this injection on every chunk load, so the common case is handed straight
		// back: no list, no per-entity casts, no change to what vanilla does with the stream.
		if (BoxRuleViews.isEmpty()) {
			loaded.forEach(adder);
			return;
		}
		List<T> entities = loaded.toList();
		entities.forEach(adder);
		for (T entity : entities) {
			if (entity instanceof Entity held && held.level() instanceof ServerLevel level
					&& BoxRuleReentry.isBox(level)) {
				BoxRuleReentry.apply(level, held);
			}
		}
	}
}
