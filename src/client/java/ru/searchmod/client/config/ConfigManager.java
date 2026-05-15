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
	/** Bumped every time the config is saved. Consumers that cache derived state from
	 *  the config (e.g. {@link ru.searchmod.client.render.xray.XRayHider}) compare this
	 *  against their cached version to skip work when nothing changed. */
	private static volatile int version = 0;

	private ConfigManager() {}

	/** Monotonic counter; increases whenever the config is mutated via {@link #save()}. */
	public static int version() {
		return version;
	}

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
		version++;
		try {
			Path p = configFile();
			Files.createDirectories(p.getParent());
			Files.writeString(p, GSON.toJson(CONFIG));
		} catch (IOException e) {
			SearchMod.LOGGER.warn("Failed to save config", e);
		}
	}
}
