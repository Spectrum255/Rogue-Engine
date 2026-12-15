package spectrum255.rogueengine.dimension;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

import spectrum255.rogueengine.lifecycle.ServerLifecycleHooks;

/**
 * Re-fills an entity that became part of a box without going through one of the add doors.
 *
 * <p>Split out of {@code ServerLevelRuleMixin} because the re-entry points live in two different classes: the
 * level's own add methods, and the section manager that brings entities back from disk. Both need the same pair of
 * jobs done, and a mixin class is not something the other mixin should be calling into.</p>
 */
public final class BoxRuleReentry {
	private BoxRuleReentry() {
	}

	/** Whether this level is a box at all, which is the check every bulk caller pays for on every world. */
	public static boolean isBox(ServerLevel level) {
		return BoxRuleViews.viewFor(level.dimension()).isPresent();
	}

	/**
	 * Puts the plan's entries on the entity and re-sends whatever its client cached at login. Idempotent, because
	 * a re-entry can pass more than one door and applying is {@code addOrUpdateTransientModifier}.
	 */
	public static void apply(ServerLevel level, Entity entity) {
		EntityRuleService.onEntityEnter(level, entity,
				ServerLifecycleHooks.current(level.getServer()).dimensions().rules());
		BoxRuleClientSync.syncEntity(level, entity);
	}
}
