package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.operation.OperationHttp;
import ca.waltermiller.mcpapi.operation.OperationRegistry;

import ca.waltermiller.mcpapi.preview.WorldBlockSink;
import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.arealock.AreaLockService;
import ca.waltermiller.mcpapi.arealock.AreaLockException;
import io.javalin.config.RoutesConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

public class RainFireEndpoint extends APIEndpoint {
    private final AreaLockService locks;
    private static final int MAX_RADIUS = 56;
    private static final int TIMEOUT_SECONDS = 30;

    public RainFireEndpoint(RoutesConfig routes, MinecraftServer server, org.slf4j.Logger logger) {
        this(routes, server, logger, new AreaLockService());
    }

    public RainFireEndpoint(RoutesConfig routes, MinecraftServer server, org.slf4j.Logger logger, AreaLockService locks) {
        super(routes, server, logger);
        this.locks = locks;
        init();
    }

    private void init() {
        routes.post("/api/world/effects/rain-fire", ctx -> {
            RainFireRequest req = ctx.bodyAsClass(RainFireRequest.class);

            if (req.radius <= 0 || req.radius > MAX_RADIUS) {
                ctx.status(400).json(Map.of("error",
                    "radius must be between 1 and " + MAX_RADIUS));
                return;
            }
            if (!(req.density >= 0.0f) || !(req.density <= 1.0f)) {
                ctx.status(400).json(Map.of("error", "density must be between 0.0 and 1.0"));
                return;
            }

            ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(req.world);
            ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
            if (world == null) {
                ctx.status(400).json(Map.of("error", "Unknown world: " + req.world));
                return;
            }

            CompletableFuture<RainFireResult> future = new CompletableFuture<>();
            String lockId = ctx.header(AreaLockService.HEADER);
            OperationHttp.dispatch(server::execute, () -> {
                try { future.complete(rainFire(world, worldKey, req, lockId)); }
                catch (Exception e) { future.completeExceptionally(e); }
            }, future);

            respond(ctx, future, TIMEOUT_SECONDS, "rain_fire",
                RainFireResult::success, RainFireResult::error,
                result -> Map.of(
                    "success", true,
                    "world", result.world(),
                    "fires_placed", result.fires_placed(),
                    "columns_considered", result.columns_considered(),
                    "center", result.center(),
                    "radius", result.radius(),
                    "density", result.density()
                ));
        });
    }

    private RainFireResult rainFire(ServerLevel world, ResourceKey<Level> worldKey, RainFireRequest req, String lockId) {
        try {
            WorldBlockSink sink = new WorldBlockSink(world);
            BlockState fireState = Blocks.FIRE.defaultBlockState();
            Random random = req.seed != null
                ? new Random(req.seed)
                : ThreadLocalRandom.current();

            int r = req.radius;
            long r2 = (long) r * r;
            int columnsConsidered = 0;
            java.util.List<BlockPos> targets = new java.util.ArrayList<>();
            AreaBounds bounds = null;

            BlockPos.MutableBlockPos placePos = new BlockPos.MutableBlockPos();
            BlockPos.MutableBlockPos belowPos = new BlockPos.MutableBlockPos();

            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if ((long) dx * dx + (long) dz * dz > r2) continue;
                    columnsConsidered++;
                    if (random.nextFloat() >= req.density) continue;

                    int x = req.x + dx;
                    int z = req.z + dz;
                    int y = world.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);

                    belowPos.set(x, y - 1, z);
                    BlockState below = world.getBlockState(belowPos);
                    if (below.isAir()
                        || below.is(Blocks.WATER)
                        || below.is(Blocks.LAVA)
                        || below.is(Blocks.FIRE)) {
                        continue;
                    }

                    placePos.set(x, y, z);
                    targets.add(placePos.immutable());
                    AreaBounds point = new AreaBounds(x, y, z, x, y, z);
                    bounds = bounds == null ? point : bounds.union(point);
                }
            }

            int firesPlaced = locks.execute(worldKey.identifier().toString(), bounds, lockId, () -> {
                int count = 0;
                for (BlockPos target : targets) {
                    if (sink.setBlockState(target, fireState, Block.UPDATE_ALL)) count++;
                }
                return count;
            }, count -> count > 0);

            LOGGER.info("rain_fire placed {} fires across {} columns at ({}, {}) r={} density={} in world {}",
                firesPlaced, columnsConsidered, req.x, req.z, r, req.density, worldKey.identifier());

            return new RainFireResult(
                true, null, worldKey.identifier().toString(),
                firesPlaced, columnsConsidered,
                Map.of("x", req.x, "z", req.z), r, req.density);
        } catch (AreaLockException e) {
            throw e;
        } catch (Exception e) {
            LOGGER.error("Error in rain_fire", e);
            return new RainFireResult(
                false, "Exception during rain_fire: " + e.getMessage(),
                null, 0, 0, null, 0, 0f);
        }
    }
}

class RainFireRequest {
    public String world; // optional, defaults to overworld
    public int x;        // center X
    public int z;        // center Z
    public int radius;   // radius in blocks (1..56)
    public float density; // per-column probability in [0.0, 1.0]
    public Long seed;    // optional random seed for reproducibility
}

record RainFireResult(
    boolean success,
    String error,
    String world,
    int fires_placed,
    int columns_considered,
    Map<String, Integer> center,
    int radius,
    float density
) {}
