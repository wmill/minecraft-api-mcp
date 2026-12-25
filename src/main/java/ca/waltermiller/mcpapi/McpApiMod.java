package ca.waltermiller.mcpapi;

import ca.waltermiller.mcpapi.database.DatabaseManager;
import net.fabricmc.api.ModInitializer;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class McpApiMod implements ModInitializer {
	public static final String MOD_ID = "mcpapi";

	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	@Override
	public void onInitialize() {
		// Renamed in 1.21.9. Lookups of unknown blocks yield air, so stored build tasks (and clients that
		// still use the old name) would silently erase instead of placing chains.
		Identifier chain = Identifier.withDefaultNamespace("chain");
		Identifier ironChain = Identifier.withDefaultNamespace("iron_chain");
		BuiltInRegistries.BLOCK.addAlias(chain, ironChain);
		BuiltInRegistries.ITEM.addAlias(chain, ironChain);
		ca.waltermiller.mcpapi.endpoints.StructureReveal.initialize();
		// Before APIServer's SERVER_STOPPING hook, so pending stages are cancelled first.
		ca.waltermiller.mcpapi.endpoints.StagedPlacement.initialize();
		net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(server -> {
			if (APIServer.markers != null) APIServer.markers.tick(server);
		});
		ServerLifecycleEvents.SERVER_STARTED.register(server -> {
			LOGGER.info("Starting web server...");
			APIServer.start(server, LOGGER);
		});

		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			APIServer.stop();
		});
	}
}
