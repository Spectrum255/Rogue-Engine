package spectrum255.rogueengine.profile;

import java.util.Objects;

import net.minecraft.resources.Identifier;

/**
 * How a profile carries rule packs: an author writes a reference, the creation path replaces it with the
 * resolved content. Keeping the two apart is what makes an already built box immune to later pack edits.
 */
public sealed interface RuleBinding permits RuleBinding.RuleReference, RuleBinding.InlinedRulePack {
	/** The author-side form: only an id, resolved through {@link RulePackCatalog} at creation. */
	record RuleReference(Identifier id) implements RuleBinding {
		public RuleReference {
			Objects.requireNonNull(id, "id");
		}
	}

	/** The snapshot-side form: the pack content itself, frozen into {@code profileJson}. */
	record InlinedRulePack(RulePack pack) implements RuleBinding {
		public InlinedRulePack {
			Objects.requireNonNull(pack, "pack");
		}
	}
}
