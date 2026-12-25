package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.buildtask.model.Build;
import ca.waltermiller.mcpapi.buildtask.model.BuildTask;
import ca.waltermiller.mcpapi.buildtask.model.TaskType;
import ca.waltermiller.mcpapi.buildtask.service.BuildService;
import ca.waltermiller.mcpapi.buildtask.service.LocationQueryService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.Javalin;
import net.minecraft.server.MinecraftServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;


@ExtendWith(MockitoExtension.class)
class BuildTaskEndpointTest {

    @Mock
    private MinecraftServer mockServer;
    @Mock
    private BuildService buildService;
    @Mock
    private LocationQueryService locationQueryService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private Javalin app;
    private String baseUrl;

    @BeforeEach
    void setUp() {
        app = Javalin.create(config -> config.http.defaultContentType = "application/json");
        new BuildTaskEndpoint(app, mockServer, LoggerFactory.getLogger(BuildTaskEndpointTest.class),
            buildService, locationQueryService);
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
    void getBuildReturnsBadRequestForInvalidId() throws Exception {
        HttpResponse<String> response = send("GET", "/api/builds/not-a-uuid", null);

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(objectMapper.readTree(response.body()).get("error").asText()).contains("Invalid build ID format");
    }

    @Test
    void queueRoutesAreGone() throws Exception {
        String build = "/api/builds/" + UUID.randomUUID();
        assertThat(sendJson("POST", "/api/builds", "{\"name\":\"build\"}").statusCode()).isEqualTo(404);
        for (String action : List.of("tasks", "execute", "replay", "clone", "audit", "translate")) {
            assertThat(sendJson("POST", build + "/" + action, "{}").statusCode()).as(action).isEqualTo(404);
        }
        assertThat(send("GET", build + "/preview", null).statusCode()).isEqualTo(404);
    }

    @Test
    void queryLocationRejectsInvalidCoordinateRange() throws Exception {
        HttpResponse<String> response = sendJson("POST", "/api/builds/query-location",
            "{\"min_x\":5,\"min_y\":0,\"min_z\":0,\"max_x\":1,\"max_y\":10,\"max_z\":10}");

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(objectMapper.readTree(response.body()).get("error").asText()).contains("Invalid coordinate range");
    }

    @Test
    void getBuildStatusReturnsBoundingBox() throws Exception {
        UUID buildId = UUID.randomUUID();
        Build build = new Build("test", "desc", "minecraft:overworld");
        build.setId(buildId);

        ObjectNode data1 = objectMapper.createObjectNode();
        data1.put("x1", 0); data1.put("y1", 64); data1.put("z1", 0);
        data1.put("x2", 5); data1.put("y2", 64); data1.put("z2", 5);
        data1.put("block_type", "minecraft:stone");

        ObjectNode data2 = objectMapper.createObjectNode();
        data2.put("x1", 10); data2.put("y1", 60); data2.put("z1", 0);
        data2.put("x2", 15); data2.put("y2", 65); data2.put("z2", 10);
        data2.put("block_type", "minecraft:dirt");

        BuildTask task1 = new BuildTask(buildId, 0, TaskType.BLOCK_FILL, data1, "fill1");
        BuildTask task2 = new BuildTask(buildId, 1, TaskType.BLOCK_FILL, data2, "fill2");

        when(buildService.getBuild(buildId)).thenReturn(Optional.of(build));
        when(buildService.getTasks(buildId)).thenReturn(List.of(task1, task2));

        HttpResponse<String> response = send("GET", "/api/builds/" + buildId, null);

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode json = objectMapper.readTree(response.body());
        JsonNode bb = json.get("bounding_box");
        assertThat(bb).isNotNull();
        assertThat(bb.get("min_x").asInt()).isEqualTo(0);
        assertThat(bb.get("min_y").asInt()).isEqualTo(60);
        assertThat(bb.get("min_z").asInt()).isEqualTo(0);
        assertThat(bb.get("max_x").asInt()).isEqualTo(15);
        assertThat(bb.get("max_y").asInt()).isEqualTo(65);
        assertThat(bb.get("max_z").asInt()).isEqualTo(10);
        assertThat(bb.get("size_x").asInt()).isEqualTo(16);
        assertThat(bb.get("size_y").asInt()).isEqualTo(6);
        assertThat(bb.get("size_z").asInt()).isEqualTo(11);
    }

    private HttpResponse<String> sendJson(String method, String path, String json) throws IOException, InterruptedException {
        return send(method, path, HttpRequest.BodyPublishers.ofString(json));
    }

    private HttpResponse<String> send(String method, String path, HttpRequest.BodyPublisher bodyPublisher)
        throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .method(method, bodyPublisher != null ? bodyPublisher : HttpRequest.BodyPublishers.noBody())
            .header("Accept", "application/json");
        if (bodyPublisher != null) {
            builder.header("Content-Type", "application/json");
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
