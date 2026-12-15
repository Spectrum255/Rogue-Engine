package spectrum255.rogueengine.platform;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import spectrum255.rogueengine.RogueEngine;

/**
 * The instance level config layout: everything under {@code config/rogueengine} spelled once instead of at every
 * call site.
 *
 * <p>{@link #createFolders()} runs while the mod loads so the skeleton is already there when somebody opens the
 * folder: dropping a save area's regions in as a prebuilt source, or copying a finished cache from another
 * install, is a file manager job, and a fresh install should not have to guess how the names are spelled.</p>
 */
public final class ConfigLayout {
	private ConfigLayout() {
	}

	/** The subfolder this mod owns; {@code configDir()} itself belongs to the loader. */
	public static Path root() {
		return RogueEngine.platform().configDir().resolve(RogueEngine.MOD_ID);
	}

	/** Finished compiles plus {@code index.json}, shared by every world of this installation. */
	public static Path prebuiltRoot() {
		return root().resolve("prebuilt");
	}

	/** Rectangles imported from a save folder or a ZIP, each with its own record file. */
	public static Path prebuiltSourceRoot() {
		return root().resolve("prebuilt-source");
	}

	/** Staging area a ZIP import is unpacked into; the import owns it and removes it again on the way out. */
	public static Path importsRoot() {
		return root().resolve("imports");
	}

	/** Local datapacks written by the config screen and by {@code admin datapack import}. */
	public static Path datapacksRoot() {
		return root().resolve("datapacks");
	}

	/**
	 * The folders worth pre-creating, which is every folder that holds something a person put there. Everything
	 * else is left to the code that owns it: {@link #importsRoot()} is transient staging its own caller creates and
	 * deletes, so pre-creating it would leave an empty folder nobody may write to; {@code permissions.json} is
	 * written with the built-in levels by its store on the first server start; and {@code diagnostics.json} only
	 * ever appears once somebody has a switch to turn on.
	 */
	private static List<Path> folders() {
		return List.of(prebuiltRoot(), prebuiltSourceRoot(), datapacksRoot());
	}

	/**
	 * Creates whatever of {@link #folders()} is missing and answers the names this call actually made.
	 *
	 * <p>Fails soft. An unusable config directory is a warning naming the path, never a load failure, which is
	 * the rule the permissions and diagnostics stores already follow: a mod that cannot write its own folder
	 * still has to let the server start.</p>
	 */
	public static List<String> createFolders() {
		List<String> created = new ArrayList<>();
		for (Path folder : folders()) {
			try {
				if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
					continue;
				}
				Files.createDirectories(folder);
				created.add(folder.getFileName().toString());
			} catch (IOException | RuntimeException failure) {
				RogueEngine.LOGGER.warn("Could not create the config folder {}: {}", folder, failure.toString());
			}
		}
		if (!created.isEmpty()) {
			RogueEngine.LOGGER.info("Created config folder(s) under {}: {}", root(), String.join(", ", created));
		}
		return created;
	}
}
