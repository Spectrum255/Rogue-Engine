package spectrum255.rogueengine.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

import spectrum255.rogueengine.client.audit.ScreenAuditHook;

/**
 * The Fabric half of {@code verification/screen-audit.ps1}: it hands {@link ScreenAuditHook} a client tick and
 * the entry point a player actually uses. What is audited, and when it is safe to run, lives in the shared hook
 * so the NeoForge module cannot drift from it.
 *
 * <p>It stays in the Fabric module because {@code ClientModInitializer} is Fabric's: the NeoForge module
 * compiles the shared client sources without Fabric API on the classpath.</p>
 */
public final class RogueEngineClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		if (!ScreenAuditHook.isArmed()) {
			return;
		}
		// Mod Menu is the only way a player reaches this screen on Fabric, and it is on the run classpath, so the
		// audit is handed its factory instead of a constructor call - which is the code the ENTRY check then runs.
		ClientTickEvents.END_CLIENT_TICK.register(minecraft -> ScreenAuditHook.onClientTick(minecraft,
				parent -> new RogueEngineModMenu().getModConfigScreenFactory().create(parent)));
	}
}
