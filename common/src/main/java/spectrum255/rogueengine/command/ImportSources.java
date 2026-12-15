package spectrum255.rogueengine.command;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.server.MinecraftServer;

import spectrum255.rogueengine.persistence.AtomicFiles;
import spectrum255.rogueengine.platform.ConfigLayout;

/**
 * Where an import command may read from.
 *
 * <p>Every import takes a path the caller types, and an import is reachable from a command block or a datapack
 * function - the highest tier those sources can hold is exactly the tier the import commands sit at. Without a
 * gate, a map that ships one function gets a read primitive over the whole server machine: point the source at
 * somebody's home directory, and whatever it holds lands in the engine's own folders where the export commands
 * can hand it back. So a source has to live under a root the operator owns outright.</p>
 *
 * <p>Two roots qualify. The server directory is where a save and its backups already sit, and
 * {@code config/rogueengine} is where {@link ConfigLayout} tells people to drop an area before importing it.
 * Anything else - an absolute path elsewhere on the machine, a {@code ..} that walks out of either - is refused
 * with the allowed roots spelled out, because the operator is the only one who can move the file in.</p>
 */
public final class ImportSources {
	private ImportSources() {
	}

	/** @throws IOException when the path resolves outside every allowed root, or crosses a link on the way */
	public static Path resolve(MinecraftServer server, String raw) throws IOException {
		List<Path> roots = new ArrayList<>();
		roots.add(server.getServerDirectory());
		roots.add(ConfigLayout.root());
		return confine(roots, raw);
	}

	/**
	 * The gate without a server in the way: the first root is also the base a relative path resolves against, and
	 * every root is offered as a place the answer may live.
	 */
	static Path confine(List<Path> roots, String raw) throws IOException {
		if (roots.isEmpty()) {
			throw new IOException("No import root is configured");
		}
		List<Path> allowed = new ArrayList<>();
		for (Path root : roots) {
			allowed.add(spelledAt(root));
		}
		Path base = allowed.get(0);
		Path given = Path.of(raw);
		if (raw.isBlank() || given.toString().isEmpty()) {
			throw new IOException("Import source is empty");
		}
		Path candidate = spelledAt(given.isAbsolute() ? given : base.resolve(given));
		for (Path root : allowed) {
			if (candidate.startsWith(root)) {
				// The root itself may be a link the operator set up; only the segments under it are the argument's.
				AtomicFiles.verifyContained(root, candidate);
				return candidate;
			}
		}
		throw new IOException("Import source must live inside " + describe(allowed) + ", got: " + candidate);
	}

	/**
	 * Absolute, normalised, and with every existing ancestor spelled the way the file system spells it. A typed
	 * source is compared against a root the server derived on its own, and on Windows the same folder has several
	 * correct spellings - an 8.3 short name, another letter's case, a junction in the install path - so a string
	 * comparison alone would refuse a file that really is inside the server directory. Resolving what exists and
	 * hanging the rest back on is what makes the answer about the folder rather than the typing, and it also turns
	 * a link that points out of the roots into a path that visibly does.
	 */
	private static Path spelledAt(Path path) {
		List<Path> missing = new ArrayList<>();
		Path existing = path.toAbsolutePath().normalize();
		while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS) && existing.getParent() != null) {
			missing.add(existing.getFileName());
			existing = existing.getParent();
		}
		if (missing.isEmpty()) {
			return existing;
		}
		try {
			Path resolved = existing.toRealPath(LinkOption.NOFOLLOW_LINKS);
			for (int index = missing.size() - 1; index >= 0; index--) {
				resolved = resolved.resolve(missing.get(index));
			}
			return resolved;
		} catch (IOException unresolved) {
			return path.toAbsolutePath().normalize();
		}
	}

	private static String describe(List<Path> roots) {
		List<String> names = new ArrayList<>();
		for (Path root : roots) {
			names.add(root.toString());
		}
		return String.join(" or ", names);
	}
}
