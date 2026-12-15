package spectrum255.rogueengine.dimension;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.instance.BoxInstance;
import spectrum255.rogueengine.profile.FamilyRole;

/**
 * How a box family is spelled in dimension keys: the body keeps the key it has always had and every satellite hangs
 * below it as {@code instance/<hex>/<role namespace>/<role path>}. Both halves of that shape are load bearing. The
 * body staying put is what keeps existing saves, inventory record filenames and quarantine folders readable with no
 * migration. The nesting is what lets {@link DimensionSeeds} and {@link BoxRuleViews}, written long before the
 * family existed, accept a member through their existing {@code instance/} guard, and it puts one box's whole
 * family under one directory on disk.
 *
 * <p>The role id keeps its namespace inside the path rather than collapsing to {@code <role path>} alone: two mods
 * that each declare a role named {@code realm} would otherwise fight over one dimension.</p>
 */
public final class FamilyKeys {
	private static final String PREFIX = "instance/";
	private static final int HEX_LENGTH = 32;

	private FamilyKeys() {
	}

	/** The box body, which is also where a player who leaves a satellite is expected to arrive. */
	public static ResourceKey<Level> body(UUID instanceId) {
		return BoxInstance.dimensionKey(instanceId);
	}

	public static ResourceKey<Level> member(UUID instanceId, Identifier roleId) {
		Objects.requireNonNull(roleId, "roleId");
		if (FamilyRole.isHome(roleId)) {
			throw new IllegalArgumentException("rogueengine:home is the box body itself, not a member dimension");
		}
		return key(hex(instanceId) + "/" + roleId.getNamespace() + "/" + roleId.getPath());
	}

	/** The body first, then the declared roles in order: the shape every occupancy union iterates over. */
	public static List<ResourceKey<Level>> family(UUID instanceId, List<Identifier> roles) {
		List<ResourceKey<Level>> keys = new ArrayList<>();
		keys.add(body(instanceId));
		for (Identifier role : roles) {
			keys.add(member(instanceId, role));
		}
		return List.copyOf(keys);
	}

	/** True for a body or a member, and for nothing else the server may hand us. */
	public static boolean isBox(ResourceKey<Level> key) {
		return address(key).isPresent();
	}

	/** Which box a dimension belongs to, whether it is the body or one of its satellites. */
	public static Optional<UUID> instanceOf(ResourceKey<Level> key) {
		return address(key).map(Address::instance);
	}

	/** The role a member dimension was cloned from, empty for a body. */
	public static Optional<Identifier> roleOf(ResourceKey<Level> key) {
		return address(key).flatMap(Address::role);
	}

	/** Membership in the strict sense: a satellite of this box, the body excluded. */
	public static boolean isMemberOf(ResourceKey<Level> key, UUID instanceId) {
		return address(key).filter(address -> address.instance().equals(instanceId) && address.role().isPresent())
				.isPresent();
	}

	/**
	 * Whether a dimension key addresses this box at all, body or satellite. This is the union every occupancy and
	 * salvage check wants, and it is the only reading of a box's extent that works for a satellite the server never
	 * loaded: an offline player saved inside the box's own nether has to be found without the dimension existing.
	 */
	public static boolean addressesBox(ResourceKey<Level> key, UUID instanceId) {
		return addressesBox(key.identifier(), instanceId);
	}

	/** The same question asked of a dimension identifier read straight out of saved player data. */
	public static boolean addressesBox(Identifier dimensionId, UUID instanceId) {
		return address(dimensionId).filter(address -> address.instance().equals(instanceId)).isPresent();
	}

	/**
	 * The read side of this class, and deliberately the only place that knows the shape. A key that is close but
	 * wrong yields nothing rather than a best guess, because every caller treats an empty answer as "this dimension
	 * is somebody else's business", and an over-eager parse would hand a foreign dimension to a box.
	 */
	private static Optional<Address> address(ResourceKey<Level> key) {
		return address(key.identifier());
	}

	private static Optional<Address> address(Identifier id) {
		if (!RogueEngine.MOD_ID.equals(id.getNamespace()) || !id.getPath().startsWith(PREFIX)) {
			return Optional.empty();
		}
		String rest = id.getPath().substring(PREFIX.length());
		int separator = rest.indexOf('/');
		Optional<UUID> instance = parseHex(separator < 0 ? rest : rest.substring(0, separator));
		if (instance.isEmpty()) {
			return Optional.empty();
		}
		if (separator < 0) {
			return Optional.of(new Address(instance.get(), Optional.empty()));
		}
		// Two segments at minimum, because an identifier is a namespace and a path; the path may itself contain
		// separators, so the split is at the first one and not at the last.
		String[] tail = rest.substring(separator + 1).split("/", 2);
		if (tail.length != 2 || !Identifier.isValidNamespace(tail[0]) || !Identifier.isValidPath(tail[1])) {
			return Optional.empty();
		}
		Identifier role = Identifier.fromNamespaceAndPath(tail[0], tail[1]);
		return Optional.of(new Address(instance.get(), FamilyRole.isHome(role)
				? Optional.empty()
				: Optional.of(role)));
	}

	/** {@link BoxInstance#dimensionKey} owns the encoding, so this only reads it back out of the body key. */
	private static String hex(UUID instanceId) {
		return BoxInstance.dimensionKey(instanceId).identifier().getPath().substring(PREFIX.length());
	}

	private static ResourceKey<Level> key(String path) {
		return ResourceKey.create(Registries.DIMENSION,
				Identifier.fromNamespaceAndPath(RogueEngine.MOD_ID, PREFIX + path));
	}

	/**
	 * Written by hand rather than handed to {@link UUID#fromString(String)}, because the path charset of an
	 * identifier is wider than the hex charset: {@code instance/1111111111111111111111111111111z/minecraft/nether}
	 * is a legal dimension key that must not read as somebody's box.
	 */
	private static Optional<UUID> parseHex(String hex) {
		if (hex.length() != HEX_LENGTH) {
			return Optional.empty();
		}
		char[] dashed = new char[HEX_LENGTH + 4];
		int out = 0;
		for (int in = 0; in < HEX_LENGTH; in++) {
			char digit = hex.charAt(in);
			if (!Character.isDigit(digit) && (digit < 'a' || digit > 'f')) {
				return Optional.empty();
			}
			if (in == 8 || in == 12 || in == 16 || in == 20) {
				dashed[out++] = '-';
			}
			dashed[out++] = digit;
		}
		return Optional.of(UUID.fromString(new String(dashed)));
	}

	private record Address(UUID instance, Optional<Identifier> role) {
	}
}
