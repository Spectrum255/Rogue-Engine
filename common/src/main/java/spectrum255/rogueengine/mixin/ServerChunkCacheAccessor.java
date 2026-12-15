package spectrum255.rogueengine.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import net.minecraft.server.level.ServerChunkCache;

/**
 * Reads the spawn latch vanilla keeps outside {@code GameRules}: {@code ServerChunkCache} copies
 * {@code Level.isSpawningMonsters} into {@code spawnEnemies} when the level prepares and refreshes it only on
 * {@code setSpawnSettings}, {@code /difficulty} and the rule-change notification this mod deliberately suppresses.
 * A box rule report that quoted {@code spawn_monsters} alone could therefore tell an operator the box is peaceful
 * while hostile mobs keep spawning in it, and the only way to know is to ask the field. Read-only by design -
 * {@code setSpawnSettings} stays the single writer, so the accessor cannot become a second path out of sync.
 */
@Mixin(ServerChunkCache.class)
public interface ServerChunkCacheAccessor {
	@Accessor("spawnEnemies")
	boolean rogueEngine$spawnEnemies();
}
