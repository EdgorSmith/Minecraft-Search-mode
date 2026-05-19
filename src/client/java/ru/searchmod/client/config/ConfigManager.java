package ru.searchmod.client.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import ru.searchmod.SearchMod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ConfigManager {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static SearchConfig CONFIG;

	private ConfigManager() {}

	private static Path configFile() {
		return FabricLoader.getInstance().getConfigDir().resolve("searchmod.json");
	}

	public static SearchConfig get() {
		if (CONFIG == null) load();
		return CONFIG;
	}

	public static synchronized void load() {
		Path p = configFile();
		try {
			if (Files.exists(p)) {
				String json = Files.readString(p);
				SearchConfig c = GSON.fromJson(json, SearchConfig.class);
				CONFIG = c != null ? c : SearchConfig.withDefaults();
					if (CONFIG.selectedBlocks == null) CONFIG.selectedBlocks = new java.util.LinkedHashSet<>();
					if (CONFIG.selectedEntities == null) CONFIG.selectedEntities = new java.util.LinkedHashSet<>();
					if (CONFIG.blockColorOverrides == null) CONFIG.blockColorOverrides = new java.util.HashMap<>();
					if (CONFIG.entityColorOverrides == null) CONFIG.entityColorOverrides = new java.util.HashMap<>();
				// Both tool-related options are now permanently enabled (their GUI
				// toggles were removed). Force them on at load so existing configs
				// where the user previously turned them off don't permanently
				// disable per-block tool selection.
				CONFIG.autoMineUseFullInventory = true;
				CONFIG.autoMinePerBlockTool = true;
			} else {
				CONFIG = SearchConfig.withDefaults();
				save();
			}
		} catch (Exception e) {
			SearchMod.LOGGER.warn("Failed to load config, using defaults", e);
			CONFIG = SearchConfig.withDefaults();
		}
	}

	public static synchronized void save() {
		if (CONFIG == null) return;
		try {
			Path p = configFile();
			Files.createDirectories(p.getParent());
			Files.writeString(p, GSON.toJson(CONFIG));
		} catch (IOException e) {
			SearchMod.LOGGER.warn("Failed to save config", e);
		}
	}
}
