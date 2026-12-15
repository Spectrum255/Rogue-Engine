package spectrum255.rogueengine.dimension;

import java.util.Objects;
import java.util.Set;

import net.minecraft.resources.Identifier;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.profile.BoxProfile;

/**
 * Decides, for one {@code SavedData} type about to be written inside a box dimension, whether it lands on disk
 * ({@link Mode#KEEP KEEP}) or lives only in memory for this session ({@link Mode#VOLATILE VOLATILE}). This is the
 * read side of a box profile's {@code independent_dimensions.persistence.foreign_saved_data} choice, split out as a
 * pure function so the whole rule is testable without a running server.
 *
 * <p>The two namespaces {@code minecraft} and {@code rogueengine} are always {@link Mode#KEEP}: the vanilla world
 * state and this mod's own per-box records are exactly the data a box must persist, so no profile setting can put
 * them at risk. Everything else - a third party writing {@code ae2:...} or {@code flux:...} next to the box - takes
 * the profile's value, and an absent or unreadable value defaults to {@link Mode#KEEP}. Fail-open throughout: the
 * policy would rather persist data it was told to drop than drop data a mod needs.</p>
 */
public final class BoxPersistencePolicy {
	public enum Mode {
		KEEP, VOLATILE
	}

	/**
	 * Namespaces whose SavedData must never be Volatile. Pre-resolved once so the caller only pays a set lookup per
	 * type, and {@code rogueengine} is read from the single source of truth rather than spelled a second time.
	 */
	private static final Set<String> EXEMPT_NAMESPACES = Set.of("minecraft", RogueEngine.MOD_ID);

	private static final BoxPersistencePolicy KEEP_ONLY = new BoxPersistencePolicy(BoxProfile.ForeignSavedData.KEEP);

	private final BoxProfile.ForeignSavedData foreignSavedData;

	private BoxPersistencePolicy(BoxProfile.ForeignSavedData foreignSavedData) {
		this.foreignSavedData = Objects.requireNonNull(foreignSavedData, "foreignSavedData");
	}

	/** The policy a box runs with, from its profile. {@code null} (a pre-persistence document) means keep everything. */
	public static BoxPersistencePolicy from(BoxProfile.ForeignSavedData foreignSavedData) {
		return foreignSavedData == null
				? KEEP_ONLY
				: new BoxPersistencePolicy(foreignSavedData);
	}

	/** The default policy: nothing but the box's own world state, and everything persists. */
	public static BoxPersistencePolicy keep() {
		return KEEP_ONLY;
	}

	/**
	 * Whether one SavedData type persists in this box. A null or namespace-less id is kept, matching the fail-open
	 * contract - an id we cannot classify is not worth risking a third party's data over.
	 */
	public Mode mode(Identifier typeId) {
		if (typeId == null || EXEMPT_NAMESPACES.contains(typeId.getNamespace())) {
			return Mode.KEEP;
		}
		return foreignSavedData == BoxProfile.ForeignSavedData.VOLATILE ? Mode.VOLATILE : Mode.KEEP;
	}
}
