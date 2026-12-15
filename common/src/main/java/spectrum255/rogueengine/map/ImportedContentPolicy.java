package spectrum255.rogueengine.map;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

/**
 * Which pieces of captured content the engine is willing to put back into a world.
 *
 * <p>A snapshot or a structure is data a map author supplies, and it is placed by the engine, not by a player.
 * Most captured block entities and entities are therefore just decoration: a furnace smelts what it was given, a
 * zombie shambles. A handful are not decoration but <em>capability</em> - they keep running whatever the file
 * tells them to, in a world the player was never meant to reach:</p>
 *
 * <ul>
 * <li>{@code minecraft:command_block} is the block entity type behind all three variants, and a stored command
 * executes at level 2 the moment the chunk loads. The engine's own permission floor exists because level 2 is
 * what a command block can hold; importing one would hand every map author that tier, world-wide rather than
 * inside their box.</li>
 * <li>{@code minecraft:structure_block} reads and writes structure files when redstone reaches it, so it is a
 * write primitive over the save and a way to place content outside the scene it came from.</li>
 * <li>{@code minecraft:test_block} and {@code minecraft:test_instance_block} run registered test functions,
 * which are another command executor wearing a different hat.</li>
 * <li>{@code minecraft:end_gateway} teleports whoever touches it to a hardcoded dimension, ignoring the portal
 * routing that keeps a box's players inside its family.</li>
 * <li>{@code minecraft:command_block_minecart} is the same command block capability with wheels, and it moves.</li>
 * </ul>
 *
 * <p>A jigsaw is <em>not</em> on the list on purpose: every pool built vanilla structure is packed with them, and
 * one only generates when a placer asks it to, so refusing it would break capturing a village street without
 * buying anything. Mob spawners and trial spawners are left alone for the same reason in reverse - they are the
 * content a box is supposed to contain.</p>
 *
 * <p>Refusal is loud rather than a silent skip: dropping one chest's worth of contents would leave a map broken
 * with nothing to read, while a named id tells the author exactly what to take out.</p>
 */
public final class ImportedContentPolicy {
	private static final Set<String> REFUSED_BLOCK_ENTITIES = Set.of("minecraft:command_block",
			"minecraft:structure_block", "minecraft:test_block", "minecraft:test_instance_block",
			"minecraft:end_gateway");
	private static final Set<String> REFUSED_ENTITIES = Set.of("minecraft:command_block_minecart");
	private static final int MAX_PASSENGER_DEPTH = 64;

	private ImportedContentPolicy() {
	}

	public static Optional<String> blockEntity(String id) {
		return REFUSED_BLOCK_ENTITIES.contains(normalize(id))
				? Optional.of("Block entity " + normalize(id) + " cannot come from captured content") : Optional.empty();
	}

	public static Optional<String> entity(String id) {
		return REFUSED_ENTITIES.contains(normalize(id))
				? Optional.of("Entity " + normalize(id) + " cannot come from captured content") : Optional.empty();
	}

	/**
	 * Walks a structure file the way {@code StructureTemplate} will read it: a block entry whose {@code nbt} is a
	 * block entity, and an entity entry whose {@code nbt} carries the type plus whoever rides it.
	 */
	public static List<String> refusalsForStructure(CompoundTag root) {
		List<String> refusals = new ArrayList<>();
		for (Tag element : root.getListOrEmpty("blocks")) {
			if (element instanceof CompoundTag entry && entry.get("nbt") instanceof CompoundTag blockEntity) {
				blockEntity(blockEntity.getStringOr("id", "")).ifPresent(refusals::add);
			}
		}
		for (Tag element : root.getListOrEmpty("entities")) {
			if (element instanceof CompoundTag entry && entry.get("nbt") instanceof CompoundTag entity) {
				refuseEntityChain(entity, 0, refusals);
			}
		}
		return refusals;
	}

	/**
	 * The passenger chain is walked because a rider is loaded by the same call that loads its vehicle, so a denied
	 * type buried under a saddle is still placed.
	 *
	 * @param sink every refusal found, in the order they were met
	 */
	public static void refuseEntityChain(CompoundTag entity, int depth, List<String> sink) {
		if (depth > MAX_PASSENGER_DEPTH) {
			return;
		}
		entity(entity.getStringOr("id", "")).ifPresent(sink::add);
		for (Tag passenger : entity.getListOrEmpty("Passengers")) {
			if (passenger instanceof CompoundTag tag) {
				refuseEntityChain(tag, depth + 1, sink);
			}
		}
	}

	/**
	 * Captured tags carry a fully qualified id, but a hand written file may leave the namespace out and the block
	 * entity loader still finds {@code minecraft:} for it, so the short form is judged the same way.
	 */
	private static String normalize(String id) {
		String trimmed = id.trim().toLowerCase(Locale.ROOT);
		return trimmed.indexOf(':') < 0 ? "minecraft:" + trimmed : trimmed;
	}
}
