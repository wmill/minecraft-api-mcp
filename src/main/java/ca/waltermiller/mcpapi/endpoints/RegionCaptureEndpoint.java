package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.snapshot.StructureNbt;
import ca.waltermiller.mcpapi.access.PlayerAccessSearch.Box;
import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.endpoints.AccessCheckEndpoint.BuildArea;
import ca.waltermiller.mcpapi.endpoints.AccessCheckEndpoint.BuildLookup;
import ca.waltermiller.mcpapi.endpoints.RegionCaptureRequest.RegionException;
import ca.waltermiller.mcpapi.snapshot.RegionSnapshot;
import io.javalin.config.RoutesConfig;
import ca.waltermiller.mcpapi.snapshot.StructureComposite;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.Heightmap;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Read-only capture of a world cuboid as gzipped structure NBT, for rendering placed builds in context.
 * {@code GET /api/world/region/nbt}. {@code POST /api/world/region/composite} captures the site of a proposed
 * placement with the uploaded structure overlaid, so a build can be previewed in place before it is placed.
 * Only already-loaded chunks are read; nothing is tracked, locked, written or recorded.
 */
public final class RegionCaptureEndpoint {
    public static final String PATH = "/api/world/region/nbt";
    public static final String COMPOSITE_PATH = "/api/world/region/composite";
    /** Decompressed size cap for an uploaded structure. */
    static final long MAX_TEMPLATE_BYTES = 64L * 1024 * 1024;

    /** Reads one world's blocks. Every method runs on the server thread. */
    public interface RegionReader {
        List<Map<String, Integer>> missingChunks(AreaBounds bounds);
        byte[] capture(AreaBounds bounds) throws IOException;
        /** The capture with {@code template} overlaid as NBT placement at {@code proposal} would write it. */
        byte[] composite(AreaBounds bounds, CompoundTag template, RegionCaptureRequest.Proposal proposal) throws IOException;
        /** The highest non-air block Y in the region's columns (any height), or {@link Integer#MIN_VALUE} if none. */
        default int surfaceTop(AreaBounds bounds) { return Integer.MIN_VALUE; }
    }

    /** A resolved world: its id, build height range and block reader. */
    public record WorldRegion(String world, int bottomY, int topYInclusive, RegionReader reader) {}

    private record Capture(String world, AreaBounds bounds, byte[] nbt) {}

    private volatile BuildLookup builds;

    public RegionCaptureEndpoint(RoutesConfig routes, MinecraftServer server) {
        this(routes, server::execute, name -> {
            var key = WorldResolver.resolveWorldKey(name);
            ServerLevel world = key == null ? null : server.getLevel(key);
            if (world == null) throw new RegionException(400, "invalid_request", "Unknown world: " + name);
            return new WorldRegion(key.identifier().toString(), world.getMinY(), world.getMaxY(),
                new RegionReader() {
                    @Override public List<Map<String, Integer>> missingChunks(AreaBounds bounds) {
                        return RegionSnapshot.missingChunks(world, bounds);
                    }

                    @Override public byte[] capture(AreaBounds bounds) throws IOException {
                        return compress(RegionSnapshot.capture(world, bounds));
                    }

                    @Override public int surfaceTop(AreaBounds bounds) {
                        int top = Integer.MIN_VALUE;
                        for (int x = bounds.min_x(); x <= bounds.max_x(); x++) {
                            for (int z = bounds.min_z(); z <= bounds.max_z(); z++) {
                                top = Math.max(top, world.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1);
                            }
                        }
                        return top;
                    }

                    @Override public byte[] composite(AreaBounds bounds, CompoundTag template,
                                                      RegionCaptureRequest.Proposal proposal) throws IOException {
                        // Upgraded and normalized through a template, like a real placement.
                        CompoundTag current = StructureNbt.load(StructureNbt.upgrade(server.getFixerUpper(), template))
                            .save(new CompoundTag());
                        Rotation rotation = Rotation.valueOf(proposal.rotation());
                        return compress(StructureComposite.apply(RegionSnapshot.capture(world, bounds), current,
                            proposal.x() - bounds.min_x(), proposal.y() - bounds.min_y(), proposal.z() - bounds.min_z(),
                            proposal.rotation(), entry -> NbtUtils.writeBlockState(
                                NbtUtils.readBlockState(BuiltInRegistries.BLOCK, entry).rotate(rotation))));
                    }
                });
        }, RegionCaptureRequest.maxVolumeFromEnv());
    }

    RegionCaptureEndpoint(RoutesConfig routes, Executor executor, Function<String, WorldRegion> resolve, long maxVolume) {
        routes.get(PATH, ctx -> {
            try {
                Map<String, String> query = new HashMap<>();
                ctx.queryParamMap().forEach((name, values) -> {
                    if (!values.isEmpty()) query.put(name, values.get(0));
                });
                var request = RegionCaptureRequest.parse(query);
                String worldName = request.world();
                AreaBounds requested = request.cuboid();
                Boolean removed = null;
                if (request.buildId() != null) {
                    BuildArea area = findBuild(request);
                    if (worldName != null && area.world() != null) {
                        var given = WorldResolver.resolveWorldKey(worldName);
                        if (given == null || !given.equals(WorldResolver.resolveWorldKey(area.world()))) {
                            throw new RegionException(400, "invalid_request", "Build " + request.buildId() + " is in " + area.world());
                        }
                    }
                    if (worldName == null) worldName = area.world();
                    removed = area.removed();
                    requested = request.aroundBuild(area.bounds());
                }
                Boolean buildRemoved = removed;
                boolean autoAbove = request.buildId() != null && blank(query.get("above"));
                respond(ctx, executor, resolve, maxVolume, worldName, requested, autoAbove, RegionReader::capture,
                    buildRemoved == null ? Map.of() : Map.of("X-Build-Removed", buildRemoved.toString()));
            } catch (RegionException e) {
                ctx.status(e.status()).json(e.payload());
            }
        });
        routes.post(COMPOSITE_PATH, ctx -> {
            try {
                var file = ctx.uploadedFile("nbt_file");
                if (file == null) throw new RegionException(400, "invalid_request", "Upload the structure as nbt_file");
                CompoundTag template;
                try (var content = file.content()) { template = readTemplate(content.readAllBytes()); }
                Map<String, String> form = new HashMap<>();
                ctx.formParamMap().forEach((name, values) -> {
                    if (!values.isEmpty()) form.put(name, values.get(0));
                });
                var proposal = RegionCaptureRequest.proposal(form, templateSize(template));
                var b = proposal.structure();
                respond(ctx, executor, resolve, maxVolume, proposal.world(), proposal.region(), blank(form.get("above")),
                    (reader, bounds) -> reader.composite(bounds, template, proposal),
                    Map.of("X-Proposed-Bounds", b.min_x() + "," + b.min_y() + "," + b.min_z() + ","
                        + b.max_x() + "," + b.max_y() + "," + b.max_z()));
            } catch (RegionException e) {
                ctx.status(e.status()).json(e.payload());
            }
        });
    }

    /** {@code bounds} with its top raised to the highest block in its columns, when that fits; otherwise unchanged. */
    static AreaBounds raised(AreaBounds bounds, WorldRegion region, long maxVolume) {
        int top = region.reader().surfaceTop(bounds);
        if (top <= bounds.max_y()) return bounds;
        int maxY = (int) Math.min(Math.min((long) top, (long) bounds.max_y() + RegionCaptureRequest.MAX_PADDING),
            region.topYInclusive());
        var raised = new AreaBounds(bounds.min_x(), bounds.min_y(), bounds.min_z(), bounds.max_x(), maxY, bounds.max_z());
        try {
            RegionCaptureRequest.checkVolume(raised, maxVolume);
            return raised;
        } catch (RegionException tooLarge) {
            return bounds;
        }
    }

    @FunctionalInterface
    private interface Read {
        byte[] read(RegionReader reader, AreaBounds bounds) throws IOException;
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    /**
     * Captures {@code target} (clamped to the world's height) on the server thread and sends it as NBT. With
     * {@code autoAbove} (no explicit {@code above}) the top is raised, by at most {@link RegionCaptureRequest#MAX_PADDING}
     * and within the volume cap, to the highest block in the region's columns, so neighbouring roofs are not cut off.
     */
    private static void respond(io.javalin.http.Context ctx, Executor executor, Function<String, WorldRegion> resolve,
                                long maxVolume, String targetWorld, AreaBounds target, boolean autoAbove, Read read,
                                Map<String, String> headers) throws Exception {
        CompletableFuture<Capture> future = new CompletableFuture<>();
        executor.execute(() -> {
            if (future.isCancelled()) return;
            try {
                var region = resolve.apply(targetWorld);
                var bounds = RegionCaptureRequest.clampY(target, region.bottomY(), region.topYInclusive());
                RegionCaptureRequest.checkVolume(bounds, maxVolume);
                var missing = region.reader().missingChunks(bounds);
                if (!missing.isEmpty()) {
                    future.completeExceptionally(new MissingChunks(missing));
                    return;
                }
                if (autoAbove) bounds = raised(bounds, region, maxVolume);
                future.complete(new Capture(region.world(), bounds, read.read(region.reader(), bounds)));
            } catch (Throwable e) { future.completeExceptionally(e); }
        });
        Capture capture;
        try {
            capture = future.get(30, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            future.cancel(false);
            ctx.status(504).json(Map.of("success", false, "code", "capture_timeout",
                "error", "Timed out waiting for the region capture; try a smaller region"));
            return;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof MissingChunks missing) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("success", false);
                body.put("code", "chunks_not_loaded");
                body.put("error", missing.chunks.size() + " chunk(s) in the region are not loaded; "
                    + "move a player nearby or narrow the region");
                body.put("missing_chunks", missing.chunks.size() > 64 ? missing.chunks.subList(0, 64) : missing.chunks);
                ctx.status(409).json(body);
                return;
            }
            if (e.getCause() instanceof RegionException region) throw region;
            if (e.getCause() instanceof IllegalArgumentException invalid) {
                throw new RegionException(400, "invalid_request", invalid.getMessage());
            }
            throw e;
        }
        var b = capture.bounds();
        ctx.header("X-Region-World", capture.world());
        ctx.header("X-Region-Origin", b.min_x() + "," + b.min_y() + "," + b.min_z());
        ctx.header("X-Region-Size", (b.max_x() - b.min_x() + 1) + "," + (b.max_y() - b.min_y() + 1)
            + "," + (b.max_z() - b.min_z() + 1));
        headers.forEach(ctx::header);
        ctx.contentType("application/octet-stream").result(capture.nbt());
    }

    /** Gzipped or plain structure NBT, under a decompressed size cap. */
    static CompoundTag readTemplate(byte[] data) {
        try {
            var input = new ByteArrayInputStream(data);
            var tracker = NbtAccounter.create(MAX_TEMPLATE_BYTES);
            return data.length >= 2 && data[0] == (byte) 0x1F && data[1] == (byte) 0x8B
                ? NbtIo.readCompressed(input, tracker)
                : NbtIo.read(new DataInputStream(input), tracker);
        } catch (IOException | RuntimeException e) {
            throw new RegionException(400, "invalid_structure", "nbt_file is not readable structure NBT: " + e.getMessage());
        }
    }

    static int[] templateSize(CompoundTag template) {
        var size = template.getListOrEmpty("size");
        int[] out = {size.getIntOr(0, 0), size.getIntOr(1, 0), size.getIntOr(2, 0)};
        if (size.size() != 3 || out[0] <= 0 || out[1] <= 0 || out[2] <= 0) {
            throw new RegionException(400, "invalid_structure", "nbt_file has no positive size");
        }
        return out;
    }

    private static byte[] compress(CompoundTag nbt) throws IOException {
        var out = new ByteArrayOutputStream();
        NbtIo.writeCompressed(nbt, out);
        return out.toByteArray();
    }

    public void setBuildLookup(BuildLookup lookup) { builds = lookup; }

    private BuildArea findBuild(RegionCaptureRequest request) {
        var lookup = builds;
        if (lookup == null) {
            throw new RegionException(503, "builds_unavailable", "Build history is unavailable; give the region as x1,y1,z1,x2,y2,z2");
        }
        Optional<BuildArea> found;
        try { found = lookup.find(request.buildId()); }
        catch (java.sql.SQLException e) {
            throw new RegionException(503, "builds_unavailable", "Could not read build history; give the region as coordinates");
        }
        BuildArea area = found.orElseThrow(() -> new RegionException(404, "build_not_found", "No build " + request.buildId()));
        Box bounds = area.bounds();
        if (bounds == null) {
            throw new RegionException(400, "build_has_no_bounds", "Build " + request.buildId() + " has no recorded coordinates");
        }
        return area;
    }

    private static final class MissingChunks extends RuntimeException {
        final List<Map<String, Integer>> chunks;

        MissingChunks(List<Map<String, Integer>> chunks) {
            super(null, null, false, false);
            this.chunks = chunks;
        }
    }
}
