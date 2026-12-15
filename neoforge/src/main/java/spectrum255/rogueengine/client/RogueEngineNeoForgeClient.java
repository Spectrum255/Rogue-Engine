package spectrum255.rogueengine.client;

import java.util.function.Supplier;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;

import spectrum255.rogueengine.RogueEngine;
import spectrum255.rogueengine.client.audit.ScreenAuditHook;
import spectrum255.rogueengine.tool.ConfigDraft;
import spectrum255.rogueengine.tool.DatapackAuthoringService;

/**
 * NeoForge's counterpart to the Fabric Mod Menu entry. 26.3 replaced the old
 * {@code IExtensionPoint.ConfigScreen} with {@link IConfigScreenFactory}, registered straight onto the
 * mod container. Dist is CLIENT so a dedicated server never constructs this class or loads the screens.
 */
@Mod(value = RogueEngine.MOD_ID, dist = Dist.CLIENT)
public final class RogueEngineNeoForgeClient {
	private final ModContainer container;

	public RogueEngineNeoForgeClient(ModContainer container) {
		this.container = container;
		// The lambda has to be typed: registerExtensionPoint is overloaded on (Class, T) and (Class, Supplier<T>).
		container.registerExtensionPoint(IConfigScreenFactory.class,
				(Supplier<IConfigScreenFactory>) () -> this::createScreen);
		if (ScreenAuditHook.isArmed()) {
			NeoForge.EVENT_BUS.addListener(this::onClientTick);
		}
	}

	/**
	 * The NeoForge half of {@code verification/screen-audit.ps1}. {@code Post} is the counterpart of Fabric's
	 * end tick, and resolving the extension point back out is the point of it: the mod list button runs exactly
	 * this lookup, and no other audit step touches it.
	 */
	private void onClientTick(ClientTickEvent.Post event) {
		ScreenAuditHook.onClientTick(Minecraft.getInstance(), parent -> this.container
				.getCustomExtension(IConfigScreenFactory.class)
				.map(factory -> factory.createScreen(this.container, parent))
				.orElse(null));
	}

	private Screen createScreen(ModContainer container, Screen parent) {
		return new RogueEngineConfigScreen(parent, new DraftState(
				new DatapackAuthoringService(DatapackAuthoringService.configRoot()), ConfigDraft.defaultDraft()));
	}
}
