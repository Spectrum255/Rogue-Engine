package spectrum255.rogueengine.dimension;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import net.minecraft.resources.Identifier;

import spectrum255.rogueengine.profile.FamilyRole;

/**
 * Which dimension a door standing inside a box is allowed to lead to.
 *
 * <p>Written as a pure decision over values because the whole feature turns on it and the call site cannot be
 * tested otherwise: a portal block answers for the trip in one method whose arguments are a level, an entity and a
 * position. Everything here is a name and a list.</p>
 *
 * <p>Only a box's own dimensions are this policy's business. A door in shared space is answered by the affiliation
 * the box left behind when the player walked out, which is a different question and is asked by
 * {@link PortalRoutingService} itself.</p>
 */
public final class PortalRoutingPolicy {
	public enum Action {
		/** The world answers this door: nothing about the box redirects it. */
		VANILLA,
		/** Send the trip to this family's member dimension of the decided role. */
		MEMBER,
		/** Send the trip to the box body itself. */
		BODY,
		/** The box owns the door but has nowhere to send it, so the trip does not happen. */
		REFUSE
	}

	/** Where the player stands, as far as a door decision cares. Shared space is not this policy's input. */
	public enum Origin {
		BOX_BODY,
		BOX_MEMBER
	}

	/** Why a door this box owns has nowhere to lead. */
	public enum Refusal {
		/** The destination's declared gate reads closed in the dimension the player stands in. */
		GATE_CLOSED,
		/** The door claims a role this box never declared, or one no data pack still registers. */
		NOT_DECLARED,
		/** The box declared the role and the dimension could not be opened for it. */
		CANNOT_OPEN
	}

	/**
	 * @param action what to do with the trip
	 * @param role the destination role, or the role that blocked the trip; empty for a body destination and VANILLA
	 * @param refusal the cause of a refusal, and empty for every other action
	 */
	public record Decision(Action action, Optional<Identifier> role, Optional<Refusal> refusal) {
		private static final Decision VANILLA = new Decision(Action.VANILLA, Optional.empty(), Optional.empty());

		public static Decision vanilla() {
			return VANILLA;
		}

		public static Decision member(Identifier roleId) {
			return new Decision(Action.MEMBER, Optional.of(roleId), Optional.empty());
		}

		public static Decision body() {
			return new Decision(Action.BODY, Optional.empty(), Optional.empty());
		}

		public static Decision refuse(Identifier roleId, Refusal refusal) {
			return new Decision(Action.REFUSE, Optional.ofNullable(roleId), Optional.of(refusal));
		}
	}

	/**
	 * What one box owns around it, reduced to what a door reads.
	 *
	 * @param independent whether the box keeps its own copies of these dimensions at all
	 * @param declared the family in the order the profile declares it
	 * @param counterparts where a member's doors lead back to, with {@code rogueengine:home} for the box body
	 * @param gateClosed the roles whose declared gate reads closed in the dimension the player stands in
	 */
	public record Family(boolean independent, List<Identifier> declared, Map<Identifier, Identifier> counterparts,
			Set<Identifier> gateClosed) {
		public Family {
			declared = List.copyOf(declared);
			counterparts = Map.copyOf(counterparts);
			gateClosed = Set.copyOf(gateClosed);
		}

		/** A box that shares the world's dimensions, which is what every box was before this feature. */
		public static Family shared(List<Identifier> declared) {
			return new Family(false, declared, Map.of(), Set.of());
		}

		public boolean declares(Identifier roleId) {
			return declared.contains(roleId);
		}
	}

	private PortalRoutingPolicy() {
	}

	/**
	 * A door leads to the role it claims, with one exception: the door of the dimension the player is standing in
	 * leads back to wherever that dimension says it came from. That is how vanilla reads both of its own doors - a
	 * nether portal in the nether goes out, a nether portal anywhere else goes in - and it is what lets a family
	 * chain, where one member's door opens on another.
	 *
	 * @param origin which kind of dimension the player is standing in
	 * @param originRole the role of that dimension, empty for a box body
	 * @param doorRole the role that claims the door block under the player, empty when none does
	 */
	public static Decision decide(Origin origin, Optional<Identifier> originRole, Optional<Identifier> doorRole,
			Family family) {
		if (doorRole.isEmpty()) {
			return Decision.vanilla();
		}
		Identifier door = doorRole.get();
		// A box that shares the outside dimensions travels to them, not to a copy, and comes back by the record it
		// left behind rather than by anything decided here.
		if (!family.independent()) {
			return Decision.vanilla();
		}
		// Independence without a named family took no position on these doors, which is the shape a stored profile
		// gets when it is derived rather than authored. Walling off every portal in every box that upgrade touched is
		// the same trap the profile-side gate was widened to avoid, so the world keeps answering the door.
		if (family.declared().isEmpty()) {
			return Decision.vanilla();
		}
		if (origin != Origin.BOX_MEMBER || originRole.filter(door::equals).isEmpty()) {
			// Anywhere but its own dimension, a door is still the door it claims to be.
			if (!family.declares(door)) {
				return Decision.refuse(door, Refusal.NOT_DECLARED);
			}
			// The gate is the destination's, which is what vanilla's own check reads; it is only never reached here,
			// because that check compares the destination key against minecraft:the_nether.
			if (family.gateClosed().contains(door)) {
				return Decision.refuse(door, Refusal.GATE_CLOSED);
			}
			return Decision.member(door);
		}
		Identifier back = family.counterparts().get(door);
		// No partner named, or a partner this box never declared: the door leads where the world says it does. A
		// role whose partner went missing is a data pack that changed underneath a running box, and a player
		// stranded inside a satellite is worse than a player who finds the world's own way home.
		if (back == null || !FamilyRole.isHome(back) && !family.declares(back)) {
			return Decision.vanilla();
		}
		if (FamilyRole.isHome(back)) {
			return Decision.body();
		}
		if (family.gateClosed().contains(back)) {
			return Decision.refuse(back, Refusal.GATE_CLOSED);
		}
		return Decision.member(back);
	}
}
