package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.operation.OperationHttp;
import ca.waltermiller.mcpapi.operation.OperationRegistry;

import io.javalin.config.RoutesConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;


public class EntitiesEndpoint extends APIEndpoint {
    private static final int TIMEOUT_SECONDS = 5;

    public EntitiesEndpoint(RoutesConfig routes, MinecraftServer server, Logger logger) {
        super(routes, server, logger);
        init();
    }

    private void init() {
        routes.get("/api/world/entities", ctx -> {
            var entityInfos = BuiltInRegistries.ENTITY_TYPE.stream()
                    .map(type -> new EntityInfo(
                            BuiltInRegistries.ENTITY_TYPE.getKey(type).toString(),
                            type.toShortString()))
                    .toList();
            ctx.json(entityInfos);
        });
        routes.post("/api/world/entities/spawn", ctx -> {
            EntitySpawnRequest req = ctx.bodyAsClass(EntitySpawnRequest.class);

            int total;
            try {
                total = EntitySpawnSpec.validate(req);
                EntityCustomizer.checkIds(req.type, req.options);
            } catch (IllegalArgumentException e) {
                ctx.status(400).json(Map.of("error", e.getMessage()));
                return;
            }

            ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(req.world);
            ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
            if (world == null) {
                ctx.status(400).json(Map.of("error", "Unknown world: " + req.world));
                return;
            }

            EntityType<?> entityType = BuiltInRegistries.ENTITY_TYPE.getValue(EntityCustomizer.entityId(req.type));
            int count = req.count != null ? req.count : 1;
            LOGGER.info("Spawning {} x {} ({} entities incl. passengers) at ({}, {}, {}) in world {}",
                    count, req.type, total, req.x, req.y, req.z, worldKey.identifier());

            CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
            OperationHttp.dispatch(server::execute, () -> {
                List<Entity> spawned = new ArrayList<>();
                try {
                    Set<String> ignored = new LinkedHashSet<>();
                    List<double[]> offsets = EntitySpawnSpec.scatterOffsets(count, EntitySpawnSpec.spread(req), new Random());
                    List<Map<String, Object>> results = new ArrayList<>();
                    for (double[] offset : offsets) {
                        double x = EntitySpawnSpec.centred(req.x) + offset[0];
                        double z = EntitySpawnSpec.centred(req.z) + offset[1];
                        Entity root = createWithPassengers(world, entityType, req.options, x, req.y, z, ignored);
                        if (!world.tryAddFreshEntityWithPassengers(root)) {
                            throw new IllegalStateException("Failed to spawn " + req.type + " in world");
                        }
                        spawned.add(root);
                        results.add(describe(root));
                    }
                    Entity first = spawned.getFirst();
                    LOGGER.info("Spawned {} entities, first {} with UUID {}", spawned.size(), req.type, first.getUUID());
                    Map<String, Object> response = new LinkedHashMap<>();
                    response.put("success", true);
                    response.put("type", req.type);
                    response.put("uuid", first.getUUID().toString());
                    response.put("position", position(first));
                    response.put("entities", results);
                    response.put("ignored", List.copyOf(ignored));
                    future.complete(response);
                } catch (Exception e) {
                    spawned.forEach(root -> root.getSelfAndPassengers().forEach(Entity::discard));
                    future.completeExceptionally(e);
                }
            }, future);

            respond(ctx, future, TIMEOUT_SECONDS, "entity spawn",
                result -> !result.containsKey("error"),
                result -> (String) result.get("error"),
                result -> result);
        });
    }

    private static Entity createWithPassengers(ServerLevel world, EntityType<?> type, SpawnOptions options,
                                               double x, double y, double z, Set<String> ignored) {
        Entity entity = create(world, type, options, BlockPos.containing(x, y, z), ignored);
        if (entity == null) {
            throw new IllegalStateException("Failed to create entity: " + BuiltInRegistries.ENTITY_TYPE.getKey(type));
        }
        entity.setPos(x, y, z);
        if (options != null && options.passengers != null) {
            for (PassengerSpec spec : options.passengers) {
                EntityType<?> passengerType = BuiltInRegistries.ENTITY_TYPE.getValue(EntityCustomizer.entityId(spec.type));
                Entity passenger = createWithPassengers(world, passengerType, spec.options, x, y, z, ignored);
                if (!passenger.startRiding(entity, true, true)) {
                    ignored.add("passenger " + spec.type + " (could not ride " + BuiltInRegistries.ENTITY_TYPE.getKey(type) + ")");
                }
            }
        }
        return entity;
    }

    private static <T extends Entity> T create(ServerLevel world, EntityType<T> type, SpawnOptions options,
                                               BlockPos pos, Set<String> ignored) {
        return type.create(world, EntityCustomizer.of(options, world, ignored), pos, EntitySpawnReason.COMMAND, false, false);
    }

    private static Map<String, Object> describe(Entity entity) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
        info.put("uuid", entity.getUUID().toString());
        info.put("position", position(entity));
        if (entity.isVehicle()) {
            info.put("passengers", entity.getPassengers().stream().map(EntitiesEndpoint::describe).toList());
        }
        return info;
    }

    private static Map<String, Object> position(Entity entity) {
        return Map.of("x", entity.getX(), "y", entity.getY(), "z", entity.getZ());
    }

}

record EntityInfo(String id, String display_name) {
}
