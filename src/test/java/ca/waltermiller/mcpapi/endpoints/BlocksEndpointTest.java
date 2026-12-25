package ca.waltermiller.mcpapi.endpoints;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import net.minecraft.server.MinecraftServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;


@ExtendWith(MockitoExtension.class)
class BlocksEndpointTest {

    @Mock
    private MinecraftServer mockServer;

    @Mock
    private Logger mockLogger;

    @Mock
    private BlocksEndpointCore mockCore;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private Javalin app;
    private String baseUrl;

    @BeforeEach
    void setUp() {
        app = Javalin.create(config -> config.http.defaultContentType = "application/json");
        new BlocksEndpoint(app, mockServer, mockLogger, mockCore, null);
        app.start(0);
        baseUrl = "http://localhost:" + app.port();
    }

    @AfterEach
    void tearDown() {
        if (app != null) {
            app.stop();
        }
    }

    @Test
    void writePropagatesTokenAndReturnsStructuredConflict() throws Exception {
        var conflict = new ca.waltermiller.mcpapi.arealock.AreaLockException("area_locked", "reserved", Map.of("reservation", Map.of("label", "house")));
        when(mockCore.setBlocks(any(), org.mockito.ArgumentMatchers.eq("owner")))
            .thenReturn(CompletableFuture.failedFuture(conflict));
        var request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/world/blocks/set"))
            .header("Content-Type", "application/json").header("X-Area-Lock-Id", "owner")
            .POST(HttpRequest.BodyPublishers.ofString("{\"start_x\":0,\"start_y\":60,\"start_z\":0,\"blocks\":[[[{\"block_name\":\"minecraft:stone\"}]]]}"))
            .build();
        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(readJson(response).get("code").asText()).isEqualTo("area_locked");
        assertThat(readJson(response).get("reservation").get("label").asText()).isEqualTo("house");
    }

    @Test
    void setBlocksReturnsOutsideLockBeforeExecutingWrite() throws Exception {
        var locks = new ca.waltermiller.mcpapi.arealock.AreaLockService();
        var bounds = new ca.waltermiller.mcpapi.arealock.AreaBounds(3109, 65, 950, 3110, 80, 951);
        String token = (String) locks.acquire("minecraft:overworld", bounds, "test").get("lock_id");
        var wrote = new java.util.concurrent.atomic.AtomicBoolean();
        when(mockCore.setBlocks(any(), org.mockito.ArgumentMatchers.eq(token))).thenAnswer(invocation -> {
            BlockSetRequest body = invocation.getArgument(0);
            assertThat(body.blocks[0][0][0].block_name).isEqualTo("minecraft:purpur_block");
            var future = new CompletableFuture<BlockSetResult>();
            GuardedPlacement.submit(Runnable::run, locks, "minecraft:overworld", token,
                () -> PlacementBounds.of(body), () -> {
                    wrote.set(true);
                    return new BlockSetResult(true, null, 1, 0, "minecraft:overworld");
                }, BlockSetResult::success, future);
            return future;
        });
        var request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/world/blocks/set"))
            .header("Content-Type", "application/json").header("X-Area-Lock-Id", token)
            .POST(HttpRequest.BodyPublishers.ofString("""
                {"start_x":3094,"start_y":71,"start_z":950,
                 "blocks":[[[{"block_name":"minecraft:purpur_block","block_states":{}}]]]}
                """))
            .build();
        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(readJson(response).get("code").asText()).isEqualTo("outside_area_lock");
        assertThat(wrote).isFalse();
    }

    @Test
    void setBlocksRecordsAnUndoableEdit(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var store = new ca.waltermiller.mcpapi.snapshot.SnapshotStore(dir, 1_000);
        var builds = org.mockito.Mockito.mock(ca.waltermiller.mcpapi.buildtask.service.BuildService.class);
        var build = new ca.waltermiller.mcpapi.buildtask.model.Build("Block edit", "", "minecraft:overworld");
        when(builds.recordBlockEdit("minecraft:overworld", 4, 60, 8, 3, 1, 2, 5, "minecraft:stone", "set_blocks")).thenReturn(build);
        var edit = new BlockEdit("minecraft:overworld", new ca.waltermiller.mcpapi.arealock.AreaBounds(4, 60, 8, 6, 60, 9),
            5, "minecraft:stone", new net.minecraft.nbt.CompoundTag(), new net.minecraft.nbt.CompoundTag());
        var done = new BlockSetResult(true, null, 5, 1, "minecraft:overworld");
        when(mockCore.setBlocks(any(), any())).thenAnswer(i -> CompletableFuture.completedFuture(done.withEdit(edit)));

        // Without snapshots or the build database the write still succeeds and says why undo is missing.
        JsonNode plain = readJson(postSet());
        assertThat(plain.get("blocks_set").asInt()).isEqualTo(5);
        assertThat(plain.get("undo_available").asBoolean()).isFalse();
        assertThat(plain.get("undo_unavailable_reason").asText()).isEqualTo("snapshots_disabled");

        app.stop();
        app = Javalin.create(config -> config.http.defaultContentType = "application/json");
        var endpoint = new BlocksEndpoint(app, mockServer, mockLogger, mockCore, store);
        app.start(0);
        baseUrl = "http://localhost:" + app.port();
        assertThat(readJson(postSet()).get("undo_unavailable_reason").asText()).isEqualTo("build_not_recorded");

        endpoint.setBuildService(builds);
        JsonNode body = readJson(postSet());
        assertThat(body.get("undo_available").asBoolean()).isTrue();
        assertThat(body.get("build_id").asText()).isEqualTo(build.getId().toString());
        assertThat(body.has("undo_unavailable_reason")).isFalse();
        assertThat(store.exists(build.getId())).isTrue();
        assertThat(store.templateExists(build.getId())).isTrue();

        // A set that stopped part-way is still recorded, and its error names the build to undo.
        var failed = new BlockSetResult(false, "boom", 0, 0, null).withEdit(edit);
        when(mockCore.setBlocks(any(), any())).thenAnswer(i -> CompletableFuture.completedFuture(failed));
        var response = postSet();
        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(readJson(response).get("error").asText()).contains("boom", "undo_build " + build.getId());

        when(mockCore.setBlocks(any(), any())).thenAnswer(i -> CompletableFuture.completedFuture(
            new BlockSetResult(true, null, 0, 1, "minecraft:overworld")));
        assertThat(readJson(postSet()).get("undo_unavailable_reason").asText()).isEqualTo("nothing_changed");
    }

    private HttpResponse<String> postSet() throws Exception {
        return httpClient.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/world/blocks/set"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"blocks\":[[[{\"block_name\":\"minecraft:stone\"}]]]}")).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode readJson(HttpResponse<String> response) throws Exception {
        return objectMapper.readTree(response.body());
    }
}
