package spectrum255.rogueengine.profile;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import net.minecraft.resources.Identifier;

import spectrum255.rogueengine.RogueEngine;

/**
 * One kind of dimension a box family may hold: which outside dimension it clones, which role its doors lead back
 * to, and which blocks count as its doors.
 *
 * <p>Writing this entry in a data pack is the whole of what it takes for another mod's dimension to join a family.
 * Nothing here names a mod, a class or a registry beyond the dimension being copied.</p>
 */
public record FamilyRole(int schemaVersion, Identifier source, Identifier counterpart, List<Portal> portals,
		Clone cloning, Optional<Identifier> gate) {
	public static final int CURRENT_SCHEMA = 1;
	/**
	 * The box body itself. Every family is anchored to it, so an entry that filed some other dimension under this
	 * name would send every return through that dimension instead. The catalog ignores such an entry rather than
	 * failing the reload that carries it.
	 */
	public static final Identifier HOME = RogueEngine.id("home");

	public FamilyRole {
		source = Objects.requireNonNull(source, "source");
		counterpart = Objects.requireNonNull(counterpart, "counterpart");
		portals = List.copyOf(portals);
		cloning = Objects.requireNonNull(cloning, "cloning");
		gate = Objects.requireNonNull(gate, "gate");
	}

	public static boolean isHome(Identifier id) {
		return HOME.equals(id);
	}

	/**
	 * The shape checks a codec cannot make. Whether the partner role actually exists is not one of them: only
	 * {@link FamilyRoleCatalog} can see the registry the name has to resolve in.
	 */
	public Optional<String> validate() {
		if (isHome(source)) {
			return Optional.of("rogueengine:home is the box body itself, not a dimension to clone");
		}
		if (source.getPath().startsWith("instance/")) {
			return Optional.of("a family role clones an outside dimension, not another box: " + source);
		}
		if (portals.isEmpty()) {
			return Optional.of("a role with no door block can never be entered: " + source);
		}
		return Optional.empty();
	}

	/** A door block, written as {@code namespace:path}, or with a leading {@code #} for a block tag. */
	public record Portal(boolean tag, Identifier id) {
		public Portal {
			id = Objects.requireNonNull(id, "id");
		}

		@Override
		public String toString() {
			return (tag ? "#" : "") + id;
		}
	}

	public enum Reseed {
		/** Every box draws its own seed, so two families never grow the same cave system. */
		PER_BOX,
		/** The seed the cloned dimension carries, so every family's member matches the outside original. */
		SHARED
	}

	/**
	 * What a member level is built out of. The defaults are vanilla's own shape for a non-overworld dimension,
	 * which is what "created the same way as vanilla" means for a satellite.
	 */
	public record Clone(boolean levelStem, boolean dimensionType, boolean derivedData, Reseed reseed) {
		public static final Clone DEFAULT = new Clone(true, true, true, Reseed.PER_BOX);

		public Clone {
			reseed = Objects.requireNonNull(reseed, "reseed");
		}
	}
}
