package ca.waltermiller.mcpapi;

import ca.waltermiller.mcpapi.snapshot.StructureNbt;
import ca.waltermiller.mcpapi.buildtask.repository.BuildRepository;
import ca.waltermiller.mcpapi.buildtask.repository.PostgreSQLBuildRepository;
import ca.waltermiller.mcpapi.buildtask.repository.PostgreSQLTaskRepository;
import ca.waltermiller.mcpapi.buildtask.repository.TaskRepository;
import ca.waltermiller.mcpapi.buildtask.service.BuildService;
import ca.waltermiller.mcpapi.buildtask.service.LocationQueryService;
import ca.waltermiller.mcpapi.database.DatabaseManager;
import ca.waltermiller.mcpapi.endpoints.BlocksEndpoint;
import ca.waltermiller.mcpapi.endpoints.BuildTaskEndpoint;
import ca.waltermiller.mcpapi.endpoints.EntitiesEndpoint;
import ca.waltermiller.mcpapi.endpoints.MessageEndpoint;
import ca.waltermiller.mcpapi.endpoints.NBTStructureEndpoint;
import ca.waltermiller.mcpapi.endpoints.PlayerTeleportEndpoint;
import ca.waltermiller.mcpapi.endpoints.PlayersEndpoint;
import ca.waltermiller.mcpapi.endpoints.PrefabEndpoint;
import ca.waltermiller.mcpapi.endpoints.RainFireEndpoint;
import ca.waltermiller.mcpapi.endpoints.TerrainSmoothEndpoint;
import ca.waltermiller.mcpapi.arealock.AreaLockService;
import ca.waltermiller.mcpapi.endpoints.AreaLockEndpoint;
import ca.waltermiller.mcpapi.snapshot.SnapshotStore;
import io.javalin.Javalin;
import io.javalin.config.RoutesConfig;
import net.minecraft.server.MinecraftServer;

import java.sql.SQLException;


public class APIServer {
    public static final int DEFAULT_PORT = 7070;

    public static Javalin app;
    public static MinecraftServer minecraftServer;
    public static org.slf4j.Logger logger;
    public static ca.waltermiller.mcpapi.marker.AreaMarkerService markers;
    public static ca.waltermiller.mcpapi.operation.OperationRegistry operations;
    private static java.util.concurrent.CompletableFuture<Void> stopping = java.util.concurrent.CompletableFuture.completedFuture(null);

    public static synchronized void start(MinecraftServer server, org.slf4j.Logger logger) {
        if (app != null || !stopping.isDone()) throw new IllegalStateException("API server is already started or stopping");
        try { startOwned(server, logger); }
        catch (RuntimeException | Error failure) { stop(); throw failure; }
    }

    private static void startOwned(MinecraftServer server, org.slf4j.Logger logger) {
        minecraftServer = server;
        APIServer.logger = logger;
        int port = DEFAULT_PORT;
        String portOverride = System.getProperty("api.port");
        if (portOverride != null && !portOverride.isBlank()) {
            try {
                port = Integer.parseInt(portOverride);
            } catch (NumberFormatException e) {
                logger.warn("Invalid api.port value '{}', falling back to {}", portOverride, DEFAULT_PORT);
            }
        }
        // Javalin only takes routes while it is being created.
        app = Javalin.create(config -> registerRoutes(config.routes, server, logger));
        logger.info("Starting web server on port {}", port);
        app.start(port);
    }

    private static void registerRoutes(RoutesConfig routes, MinecraftServer server, org.slf4j.Logger logger) {
        AreaLockService locks = new AreaLockService();
        var surveyOccupancy = new ca.waltermiller.mcpapi.survey.SurveyOccupancy();
        operations = new ca.waltermiller.mcpapi.operation.OperationRegistry();
        ca.waltermiller.mcpapi.operation.OperationHttp.install(routes, operations);

        routes.get("/api/test", ctx -> ctx.result("Server is running"));

        new AreaLockEndpoint(routes, server, locks);
        markers = new ca.waltermiller.mcpapi.marker.AreaMarkerService();
        new ca.waltermiller.mcpapi.endpoints.AreaMarkerEndpoint(routes, server, markers);

        // Initialize existing endpoints
        new EntitiesEndpoint(routes, server, logger);
        new ca.waltermiller.mcpapi.endpoints.SiteSurveyEndpoint(routes, server, locks, surveyOccupancy);
        new ca.waltermiller.mcpapi.endpoints.PlotSearchEndpoint(routes, server, locks, surveyOccupancy);
        var accessEndpoint = new ca.waltermiller.mcpapi.endpoints.AccessCheckEndpoint(routes, server);
        var regionEndpoint = new ca.waltermiller.mcpapi.endpoints.RegionCaptureEndpoint(routes, server);
        new PlayersEndpoint(routes, server, logger);
        new MessageEndpoint(routes, server, logger);
        new PlayerTeleportEndpoint(routes, server, logger);
        SnapshotStore snapshots = null;
        try {
            snapshots = SnapshotStore.fromEnvironment(
                server.getServerDirectory() != null ? server.getServerDirectory() : java.nio.file.Path.of(""),
                nbt -> StructureNbt.upgrade(server.getFixerUpper(), nbt));
        } catch (IllegalArgumentException e) {
            logger.warn("Undo snapshots disabled: {}", e.getMessage());
        }
        BlocksEndpoint blocksEndpoint = new BlocksEndpoint(routes, server, logger, locks, snapshots);
        NBTStructureEndpoint nbtEndpoint = new NBTStructureEndpoint(routes, server, logger, locks, surveyOccupancy, snapshots);
        PrefabEndpoint prefabEndpoint = new PrefabEndpoint(routes, server, logger, locks, snapshots);
        new RainFireEndpoint(routes, server, logger, locks);
        TerrainSmoothEndpoint terrainEndpoint = new TerrainSmoothEndpoint(routes, server, logger, locks, surveyOccupancy, snapshots);

        // Initialize build task management system
        try {
            initializeBuildTaskSystem(routes, server, logger, blocksEndpoint, prefabEndpoint, nbtEndpoint, terrainEndpoint, locks, surveyOccupancy, snapshots,
                accessEndpoint, regionEndpoint);
        } catch (SQLException | RuntimeException e) {
            logger.error("Failed to initialize build task system", e);
            // Continue without build task system if database is not available
            logger.warn("Build task management endpoints will not be available");
            DatabaseManager.getInstance().shutdown();
        }
    }
    
    private static void initializeBuildTaskSystem(RoutesConfig routes, MinecraftServer server, org.slf4j.Logger logger,
                                                   BlocksEndpoint blocksEndpoint, PrefabEndpoint prefabEndpoint, NBTStructureEndpoint nbtEndpoint, TerrainSmoothEndpoint terrainEndpoint,
                                                   AreaLockService locks,
                                                   ca.waltermiller.mcpapi.survey.SurveyOccupancy surveyOccupancy,
                                                   SnapshotStore snapshots,
                                                   ca.waltermiller.mcpapi.endpoints.AccessCheckEndpoint accessEndpoint,
                                                   ca.waltermiller.mcpapi.endpoints.RegionCaptureEndpoint regionEndpoint)
            throws SQLException {
        logger.info("Initializing build task management system...");
        
        // Initialize database
        DatabaseManager databaseManager = DatabaseManager.getInstance();
        databaseManager.initialize();
        var recovered = ca.waltermiller.mcpapi.buildtask.repository.InterruptedExecutions.fail(databaseManager.getDatabaseConfig());
        if (recovered.builds() > 0 || recovered.tasks() > 0) {
            logger.warn("Marked {} interrupted build(s) and {} interrupted task(s) FAILED", recovered.builds(), recovered.tasks());
        }

        // Create repositories
        BuildRepository buildRepository = new PostgreSQLBuildRepository(databaseManager.getDatabaseConfig());
        TaskRepository taskRepository = new PostgreSQLTaskRepository(databaseManager.getDatabaseConfig());
        
        // Create services
        BuildService buildService = new BuildService(buildRepository, taskRepository,
            new ca.waltermiller.mcpapi.buildtask.repository.PostgreSQLBuildSourceRepository(databaseManager.getDatabaseConfig()));
        LocationQueryService locationQueryService = new LocationQueryService(buildRepository, taskRepository);
        
        // Wire build service into NBT endpoint for spatial record-keeping
        blocksEndpoint.setBuildService(buildService);
        prefabEndpoint.setBuildService(buildService);
        nbtEndpoint.setBuildService(buildService);
        terrainEndpoint.setBuildService(buildService);
        surveyOccupancy.setBuildRepository(buildRepository);
        surveyOccupancy.setTaskRepository(taskRepository);
        ca.waltermiller.mcpapi.endpoints.AccessCheckEndpoint.BuildLookup buildLookup = id -> {
            var build = buildRepository.findById(id);
            if (build.isEmpty()) return java.util.Optional.empty();
            ca.waltermiller.mcpapi.access.PlayerAccessSearch.Box bounds = null;
            for (var task : taskRepository.findByBuildIdOrdered(id)) {
                var c = task.getCoordinates();
                if (c == null) continue;
                var box = new ca.waltermiller.mcpapi.access.PlayerAccessSearch.Box(c.getMinX(), c.getMinY(), c.getMinZ(),
                    c.getMaxX(), c.getMaxY(), c.getMaxZ());
                bounds = bounds == null ? box : bounds.union(box);
            }
            return java.util.Optional.of(new ca.waltermiller.mcpapi.endpoints.AccessCheckEndpoint.BuildArea(
                build.get().getWorld(), build.get().getStatus().removedFromWorld(), bounds));
        };
        accessEndpoint.setBuildLookup(buildLookup);
        regionEndpoint.setBuildLookup(buildLookup);

        // Create and register build task endpoint
        new BuildTaskEndpoint(routes, server, logger, buildService, locationQueryService,
            locks, snapshots);

        logger.info("Build task management system initialized successfully");
    }

    public static synchronized void stop() {
        if (!stopping.isDone()) return;
        if (app == null && operations == null) return;
        if (operations != null) operations.closeAdmission();
        Javalin http = app;
        var registry = operations;
        var log = logger;
        app = null;
        if (markers != null) { markers.clear(); markers = null; }
        minecraftServer = null;
        logger = null;
        // Never block Fabric's server thread on callbacks which need that thread.
        stopping = new java.util.concurrent.CompletableFuture<>();
        Thread cleanup = new Thread(() -> {
            try {
                if (http != null) http.stop();
                if (registry != null) registry.close();
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                boolean settled = true;
                if (registry != null) settled &= registry.workers.awaitTermination(Math.max(0, deadline - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS);
                if (!settled && log != null) log.warn("API shutdown left unresolved background work after ten seconds");
            } catch (Exception failure) {
                if (log != null) log.error("API shutdown failed", failure);
            } finally {
                if (registry != null) registry.close();
                DatabaseManager.getInstance().shutdown();
                synchronized (APIServer.class) { operations = null; stopping.complete(null); }
            }
        }, "mcp-api-shutdown");
        cleanup.start();
    }

    public static synchronized java.util.concurrent.CompletableFuture<Void> stopped() { return stopping; }
}
