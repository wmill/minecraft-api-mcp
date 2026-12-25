package ca.waltermiller.mcpapi.endpoints;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;

/**
 * Resolves world identifier strings (e.g. "minecraft:the_nether") to registry keys.
 */
public final class WorldResolver {

    private WorldResolver() {
    }

    /**
     * Returns the registry key for the given world identifier, {@link Level#OVERWORLD}
     * when the identifier is null or blank, or null when the identifier is malformed.
     */
    public static ResourceKey<Level> resolveWorldKey(String world) {
        if (world == null || world.isBlank()) {
            return Level.OVERWORLD;
        }
        Identifier id = Identifier.tryParse(world);
        return id != null ? ResourceKey.create(Registries.DIMENSION, id) : null;
    }
}
