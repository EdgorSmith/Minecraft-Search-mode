package ru.searchmod.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.ResourceLocation;
import org.lwjgl.glfw.GLFW;
import ru.searchmod.client.automine.AutoMiner;
import ru.searchmod.client.config.ConfigManager;
import ru.searchmod.client.gui.SearchScreen;
import ru.searchmod.client.render.SearchRenderer;
import ru.searchmod.client.scan.SearchScanner;

public class SearchModClient implements ClientModInitializer {

	private static KeyMapping openMenuKey;
	private static KeyMapping toggleEnabledKey;
	private static KeyMapping toggleAutoMineKey;

	/** Exposes the "open menu" binding so {@link ru.searchmod.client.gui.SearchScreen}
	 *  can detect a re-press of the same key to toggle itself closed. */
	public static KeyMapping getOpenMenuKey() {
		return openMenuKey;
	}

	@Override
	public void onInitializeClient() {
		ConfigManager.load();

		KeyMapping.Category category = KeyMapping.Category.register(
				ResourceLocation.fromNamespaceAndPath("searchmod", "main"));

		openMenuKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
				"key.searchmod.open_menu",
				InputConstants.Type.KEYSYM,
				GLFW.GLFW_KEY_R,
				category));

		toggleEnabledKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
				"key.searchmod.toggle_enabled",
				InputConstants.Type.KEYSYM,
				GLFW.GLFW_KEY_G,
				category));

		toggleAutoMineKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
				"key.searchmod.toggle_automine",
				InputConstants.Type.KEYSYM,
				GLFW.GLFW_KEY_B,
				category));

		ClientTickEvents.END_CLIENT_TICK.register(mc -> {
			while (openMenuKey.consumeClick()) {
				if (mc.screen == null) {
					mc.setScreen(new SearchScreen());
				}
			}
			while (toggleEnabledKey.consumeClick()) {
				ConfigManager.get().enabled = !ConfigManager.get().enabled;
				ConfigManager.save();
			}
			while (toggleAutoMineKey.consumeClick()) {
				AutoMiner.toggle();
			}
			SearchScanner.onClientTick(mc);
			AutoMiner.onClientTick(mc);
		});

		SearchRenderer.register();
	}
}
