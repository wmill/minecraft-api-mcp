package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.arealock.AreaLockService;
import ca.waltermiller.mcpapi.survey.SiteSurvey;
import ca.waltermiller.mcpapi.survey.SurveyOccupancy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.*;

class PlotSearchEndpointTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Flat ground at walking Y 64, a hill (walking Y up to 74) around x 10, chunks with x >= 0 loaded. */
    private static class Terrain implements SiteSurvey.Terrain {
        static int walking(int x, int z) { return 64 + Math.max(0, 10 - Math.abs(x - 10)); }
        public int bottomY() { return -64; }
        public int topYInclusive() { return 319; }
        public boolean ceiling() { return false; }
        public boolean chunkLoaded(int x, int z) { return x >= 0; }
        public int surfaceY(int x, int z) { return walking(x, z); }
        public SiteSurvey.Cell cell(int x, int y, int z) {
            boolean solid = y < walking(x, z);
            return new SiteSurvey.Cell(!solid, false, false, false, solid, solid);
        }
    }

    @Test void findsPlotsAvoidingReservationsAndReportsTheSearch() throws Exception {
        var app = Javalin.create();
        var locks = new AreaLockService();
        try {
            new PlotSearchEndpoint(app, Runnable::run,
                name -> new SiteSurveyEndpoint.WorldTerrain("minecraft:overworld", new Terrain()), locks, new SurveyOccupancy());
            app.start(0);
            String own = (String) locks.acquire("minecraft:overworld", new AreaBounds(30, 60, 0, 39, 80, 39), "mine").get("lock_id");

            var json = post(app, "{\"x1\":0,\"z1\":0,\"x2\":39,\"z2\":19,\"width\":6,\"length\":4,\"limit\":3}");
            assertThat(json.path("success").asBoolean()).isTrue();
            var plots = json.path("plots");
            assertThat(plots.size()).isEqualTo(3);
            var best = plots.get(0);
            assertThat(best.path("rank").asInt()).isEqualTo(1);
            assertThat(best.path("cut_blocks").asLong() + best.path("fill_blocks").asLong()).isZero();
            assertThat(best.path("walking_y").asInt()).isEqualTo(64);
            // Flat land east of the hill, outside the reservation at x 30..39 (plus 2 clearance).
            assertThat(best.path("bounds").path("min_x").asInt()).isGreaterThanOrEqualTo(20);
            for (var plot : plots) assertThat(plot.path("bounds").path("max_x").asInt()).isLessThan(28);
            assertThat(best.path("placement").path("y").asInt()).isEqualTo(64);
            assertThat(json.path("search").path("reservations").asInt()).isEqualTo(1);
            assertThat(json.path("search").path("builds").path("status").asText()).isEqualTo("unavailable");
            assertThat(json.path("search").path("rejected").path("occupied").asLong()).isPositive();

            // The caller's own reservation is buildable land.
            var mine = post(app, "{\"x1\":0,\"z1\":0,\"x2\":39,\"z2\":19,\"width\":6,\"length\":4,\"limit\":20,\"lock_id\":\"" + own + "\"}");
            assertThat(mine.path("search").path("reservations").asInt()).isZero();
            boolean inside = false;
            for (var plot : mine.path("plots")) inside |= plot.path("bounds").path("min_x").asInt() >= 30;
            assertThat(inside).isTrue();

            // A rotated plot's placement origin is its north-east corner with CLOCKWISE_90.
            var rotated = post(app, "{\"x1\":30,\"z1\":0,\"x2\":33,\"z2\":19,\"width\":10,\"length\":3,\"avoid_reservations\":false}");
            var plot = rotated.path("plots").get(0);
            assertThat(plot.path("rotated").asBoolean()).isTrue();
            assertThat(plot.path("placement").path("rotation").asText()).isEqualTo("CLOCKWISE_90");
            assertThat(plot.path("placement").path("x").asInt()).isEqualTo(plot.path("bounds").path("max_x").asInt());
            assertThat(plot.path("placement").path("z").asInt()).isEqualTo(plot.path("bounds").path("min_z").asInt());

            // Partly unloaded areas still search the loaded part.
            var partial = post(app, "{\"x1\":-32,\"z1\":0,\"x2\":39,\"z2\":9,\"width\":5,\"length\":5,\"avoid_reservations\":false}");
            assertThat(partial.path("search").path("unloaded_columns").asInt()).isEqualTo(320);
            assertThat(partial.path("plots").size()).isPositive();
        } finally { app.stop(); }
    }

    @Test void validationAndUnloadedAreas() throws Exception {
        var app = Javalin.create();
        try {
            new PlotSearchEndpoint(app, Runnable::run,
                name -> new SiteSurveyEndpoint.WorldTerrain("minecraft:overworld", new Terrain()), new AreaLockService(), new SurveyOccupancy());
            app.start(0);
            for (String body : new String[] {
                "{}", "[]", "{\"x1\":0,\"z1\":0,\"x2\":9,\"z2\":9}",
                "{\"x1\":0,\"z1\":0,\"x2\":300,\"z2\":300,\"width\":5,\"length\":5}",
                "{\"x1\":0,\"z1\":0,\"x2\":9,\"z2\":9,\"width\":5,\"length\":5,\"max_water\":\"some\"}",
                "{\"x1\":0,\"z1\":0,\"x2\":9,\"z2\":9,\"width\":5,\"length\":5,\"limit\":0}",
                "{\"x1\":0,\"z1\":0,\"x2\":9,\"z2\":9,\"width\":5,\"length\":5,\"allow_rotation\":\"yes\"}",
                "{\"x1\":0,\"z1\":0,\"x2\":9,\"z2\":9,\"width\":5,\"length\":5,\"lock_id\":\"\"}"
            }) {
                var response = send(app, body);
                assertThat(response.statusCode()).as(body).isEqualTo(400);
                assertThat(JSON.readTree(response.body()).path("code").asText()).as(body).isEqualTo("invalid_request");
            }
            var unloaded = send(app, "{\"x1\":-40,\"z1\":0,\"x2\":-20,\"z2\":9,\"width\":5,\"length\":5}");
            assertThat(unloaded.statusCode()).isEqualTo(400);
            assertThat(JSON.readTree(unloaded.body()).path("code").asText()).isEqualTo("unloaded_chunks");
            // A footprint bigger than the area simply finds nothing.
            var tooBig = post(app, "{\"x1\":0,\"z1\":0,\"x2\":4,\"z2\":4,\"width\":8,\"length\":8}");
            assertThat(tooBig.path("plots").size()).isZero();
            assertThat(tooBig.path("search").path("candidates").asLong()).isZero();
        } finally { app.stop(); }
    }

    private static JsonNode post(Javalin app, String body) throws Exception {
        var response = send(app, body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static HttpResponse<String> send(Javalin app, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + PlotSearchEndpoint.PATH))
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }
}
