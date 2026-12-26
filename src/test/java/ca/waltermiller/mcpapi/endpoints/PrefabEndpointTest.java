package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.TestServer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.buildtask.model.Build;
import ca.waltermiller.mcpapi.buildtask.service.BuildService;
import ca.waltermiller.mcpapi.operation.OperationHttp;
import ca.waltermiller.mcpapi.operation.OperationRegistry;
import ca.waltermiller.mcpapi.snapshot.SnapshotStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

class PrefabEndpointTest {
    private final PrefabEndpointCore core = mock(PrefabEndpointCore.class);
    private int port;

    @Test void prefabsReturnHowToUndoThem(@TempDir Path dir) throws Exception {
        var store = new SnapshotStore(dir, 1_000);
        var builds = mock(BuildService.class);
        var build = new Build("Block edit", "", "minecraft:overworld");
        when(builds.recordBlockEdit("minecraft:overworld", 4, 60, 8, 1, 2, 1, 2, "minecraft:oak_door", "place_door_line"))
            .thenReturn(build);
        var edit = new BlockEdit("minecraft:overworld", new AreaBounds(4, 60, 8, 4, 61, 8), 2, "minecraft:oak_door",
            new CompoundTag(), new CompoundTag());
        var placed = new DoorResult(true, null, "minecraft:overworld", 1, "north", "left", false);
        var operations = new OperationRegistry();
        Javalin app = TestServer.start(routes -> {
            OperationHttp.install(routes, operations);
            var endpoint = new PrefabEndpoint(routes, mock(MinecraftServer.class), LoggerFactory.getLogger("test"), core, store);
            endpoint.setBuildService(builds);
        });
        try {
            port = app.port();

            JsonNode body = door(200, new Edited<>(placed, edit, null));
            assertThat(body.get("doors_placed").asInt()).isEqualTo(1);
            assertThat(body.get("undo_available").asBoolean()).isTrue();
            assertThat(body.get("build_id").asText()).isEqualTo(build.getId().toString());
            assertThat(store.exists(build.getId())).isTrue();
            assertThat(store.templateExists(build.getId())).isTrue();

            body = door(200, new Edited<>(placed, null, null));
            assertThat(body.get("undo_unavailable_reason").asText()).isEqualTo("nothing_changed");
            assertThat(body.has("build_id")).isFalse();
            body = door(200, new Edited<>(placed, null, "snapshot_too_large"));
            assertThat(body.get("undo_unavailable_reason").asText()).isEqualTo("snapshot_too_large");

            // A placement that stopped part-way is still recorded, and its error names the build to undo.
            var failed = new DoorResult(false, "boom", null, 0, null, null, false);
            assertThat(door(500, new Edited<>(failed, edit, null)).get("error").asText())
                .contains("boom", "undo_build " + build.getId());
            var rejected = new DoorResult(false, "Block is not a door", null, 0, null, null, false, 400);
            assertThat(door(400, new Edited<>(rejected, null, null)).get("error").asText()).isEqualTo("Block is not a door");
        } finally {
            app.stop();
        }
    }

    @Test void snapshotBoundsAreClippedToTheWorld() {
        assertThat(UndoableBlockSink.clip(new AreaBounds(0, -70, 0, 1, 5_000, 1), -64, 319))
            .isEqualTo(new AreaBounds(0, -64, 0, 1, 319, 1));
        assertThat(UndoableBlockSink.clip(new AreaBounds(0, 320, 0, 1, 330, 1), -64, 319)).isNull();
    }

    private JsonNode door(int status, Edited<DoorResult> result) throws Exception {
        when(core.placeDoor(any(), eq(null))).thenReturn(CompletableFuture.completedFuture(result));
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/world/prefabs/door")).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"facing\":\"north\",\"block_type\":\"minecraft:oak_door\"}")).build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return new ObjectMapper().readTree(response.body());
    }
}
