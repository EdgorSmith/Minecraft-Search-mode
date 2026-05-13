package ru.searchmod;

import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SearchMod implements ModInitializer {
	public static final String MOD_ID = "searchmod";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	@Override
	public void onInitialize() {
		LOGGER.info("[SearchMod] init (server side stub — most logic is client-only)");
	}
}
