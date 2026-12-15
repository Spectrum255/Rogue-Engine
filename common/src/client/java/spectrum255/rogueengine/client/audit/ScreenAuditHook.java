package spectrum255.rogueengine.client.audit;

import java.nio.file.Path;
import java.util.function.UnaryOperator;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * The whole screen audit driver, so that a NeoForge client is measured against exactly the same checks as a
 * Fabric one instead of against a copy that can drift. Each module keeps only the two lines that hand this
 * class a client tick and its own entry point: Fabric registers {@code ClientTickEvents.END_CLIENT_TICK},
 * NeoForge listens for {@code ClientTickEvent.Post}.
 *
 * <p>Deliberately inert unless {@code -Drogue.screenAudit} names a report file, which is what lets an ordinary
 * start pay nothing for it and keeps {@code client-acceptance} from noticing this class exists.</p>
 */
public final class ScreenAuditHook {
	/** Roughly a minute of ticks: long enough for a resource reload, short enough to never hang a run. */
	private static final int MAX_WAIT_TICKS = 1200;

	private static final ScreenAuditHook INSTANCE = new ScreenAuditHook();

	private final String report;
	private int waited;
	private boolean ran;

	private ScreenAuditHook() {
		String property = System.getProperty("rogue.screenAudit");
		this.report = property == null || property.isBlank() ? null : property;
	}

	/** False on an ordinary start, so a module can skip registering a tick listener entirely. */
	public static boolean isArmed() {
		return INSTANCE.report != null;
	}

	/**
	 * Call once per client tick. {@code entry} reproduces how the loader itself opens the configuration screen:
	 * it is handed the screen that is currently shown and returns whatever its own config screen entry point
	 * builds from that. It may be null when the entry point belongs to a third party mod that is not installed.
	 */
	public static void onClientTick(Minecraft minecraft, UnaryOperator<Screen> entry) {
		if (!isArmed() || INSTANCE.ran) {
			return;
		}
		// The first ticks can run while the resource manager is still reloading, and a language that is not
		// loaded yet makes every label measure as its own key - which the text audit would then report as an
		// overflow. Vanilla's own strings resolve first, so this waits for the mod's too; NeoForge only starts
		// emitting client ticks after the first reload, so over there the wait is simply already over.
		if (INSTANCE.waited < MAX_WAIT_TICKS && !ready()) {
			INSTANCE.waited++;
			return;
		}
		INSTANCE.ran = true;
		try {
			new ScreenAudit(minecraft, Path.of(INSTANCE.report), entry).run();
		} finally {
			// Stopping even when the audit blew up is what turns a broken run into a report and an exit code
			// rather than a client that hangs until someone kills it.
			minecraft.stop();
		}
	}

	/** Both languages in play: vanilla's proves a language is loaded at all, ours proves the reload finished. */
	private static boolean ready() {
		return !"gui.done".equals(Component.translatable("gui.done").getString())
				&& !"rogueengine.config.save".equals(Component.translatable("rogueengine.config.save").getString());
	}
}
