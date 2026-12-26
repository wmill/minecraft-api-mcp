package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.TestServer;
import ca.waltermiller.mcpapi.arealock.AreaLockService;
import ca.waltermiller.mcpapi.survey.SiteSurvey;
import ca.waltermiller.mcpapi.survey.SurveyOccupancy;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.*;

class SiteSurveyEndpointTest {
    private static class Terrain implements SiteSurvey.Terrain {
        public int bottomY() { return -64; }
        public int topYInclusive() { return 319; }
        public boolean ceiling() { return false; }
        public boolean chunkLoaded(int x, int z) { return x >= 0; }
        public int surfaceY(int x, int z) { return 64; }
        public SiteSurvey.Cell cell(int x, int y, int z) { return new SiteSurvey.Cell(false, false, false, false, true, true); }
    }

    @Test void httpContractAndValidation() throws Exception {
        var app = TestServer.start(routes -> {
            new SiteSurveyEndpoint(routes, Runnable::run, name -> {
                if (name != null && !name.equals("minecraft:overworld")) throw new IllegalArgumentException("Unknown world");
                return new SiteSurveyEndpoint.WorldTerrain("minecraft:overworld", new Terrain());
            }, new AreaLockService(), new SurveyOccupancy());
        });
        try {
            var response = send(app, "{\"x1\":39,\"z1\":39,\"x2\":0,\"z2\":0}");
            assertThat(response.statusCode()).isEqualTo(200);
            var json = new ObjectMapper().readTree(response.body());
            assertThat(json.path("bounds").path("min_x").asInt()).isZero();
            assertThat(json.path("size").path("columns").asInt()).isEqualTo(1600);
            assertThat(json.path("grading").path("suggested_walking_y").asInt()).isEqualTo(64);
            assertThat(json.path("builds").path("status").asText()).isEqualTo("unavailable");
            assertThat(response.body().getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThan(6000);
            assertThat(json.has("heights")).isFalse();
            assertThat(json.has("ground_grid")).isFalse();
            var withGrid = new ObjectMapper().readTree(send(app, "{\"x1\":0,\"z1\":0,\"x2\":2,\"z2\":1,\"include_grid\":true}").body());
            assertThat(withGrid.path("ground_grid").size()).isEqualTo(3);
            assertThat(withGrid.path("ground_grid").get(2).size()).isEqualTo(2);
            assertThat(withGrid.path("ground_grid").get(2).get(1).asInt()).isEqualTo(64);
            for (String body : new String[] {
                "{}", "[]", "{", "{\"x1\":0.1,\"z1\":0,\"x2\":0,\"z2\":0}",
                "{\"x1\":2147483648,\"z1\":0,\"x2\":0,\"z2\":0}",
                "{\"x1\":0,\"z1\":0,\"x2\":100,\"z2\":100}",
                "{\"x1\":0,\"z1\":0,\"x2\":0,\"z2\":0,\"world\":5}",
                "{\"x1\":0,\"z1\":0,\"x2\":0,\"z2\":0,\"world\":\"missing\"}",
                "{\"x1\":0,\"z1\":0,\"x2\":0,\"z2\":0,\"lock_id\":5}",
                "{\"x1\":0,\"z1\":0,\"x2\":0,\"z2\":0,\"lock_id\":\"\"}",
                "{\"x1\":0,\"z1\":0,\"x2\":0,\"z2\":0,\"include_grid\":\"yes\"}"
            }) {
                var invalid = send(app, body);
                assertThat(invalid.statusCode()).as(body).isEqualTo(400);
                assertThat(new ObjectMapper().readTree(invalid.body()).path("code").asText()).isEqualTo("invalid_request");
            }
            var unloaded = send(app, "{\"x1\":-1,\"z1\":0,\"x2\":0,\"z2\":0}");
            assertThat(unloaded.statusCode()).isEqualTo(400);
            assertThat(new ObjectMapper().readTree(unloaded.body()).path("missing_chunks").get(0).path("x").asInt()).isEqualTo(-1);
        } finally { app.stop(); }
    }

    @Test void ownReservationIsReportedApartFromOverlaps() throws Exception {
        var locks = new AreaLockService();
        var app = TestServer.start(routes -> new SiteSurveyEndpoint(routes, Runnable::run,
            name -> new SiteSurveyEndpoint.WorldTerrain("minecraft:overworld", new Terrain()),
            locks, new SurveyOccupancy()));
        try {
            String own = (String) locks.acquire("minecraft:overworld",
                new ca.waltermiller.mcpapi.arealock.AreaBounds(0, 60, 0, 20, 80, 20), "mine").get("lock_id");
            String other = (String) locks.acquire("minecraft:overworld",
                new ca.waltermiller.mcpapi.arealock.AreaBounds(25, 60, 0, 30, 80, 5), "theirs").get("lock_id");
            var expiresBefore = locks.peek(own).get("expires_at");

            // Without a token both reservations are overlaps and there is no own_reservation.
            var plain = new ObjectMapper().readTree(send(app, "{\"x1\":0,\"z1\":0,\"x2\":29,\"z2\":9}").body());
            assertThat(plain.path("reservations").path("total").asInt()).isEqualTo(2);
            assertThat(plain.has("own_reservation")).isFalse();

            // With the caller's token: only the other reservation overlaps; own is reported, not covering x 21..29.
            var mine = new ObjectMapper().readTree(send(app,
                "{\"x1\":0,\"z1\":0,\"x2\":29,\"z2\":9,\"lock_id\":\"" + own + "\"}").body());
            assertThat(mine.path("reservations").path("total").asInt()).isEqualTo(1);
            assertThat(mine.path("reservations").path("entries").get(0).path("label").asText()).isEqualTo("theirs");
            assertThat(mine.path("own_reservation").path("status").asText()).isEqualTo("active");
            assertThat(mine.path("own_reservation").path("label").asText()).isEqualTo("mine");
            assertThat(mine.path("own_reservation").path("covers_footprint").asBoolean()).isFalse();
            assertThat(mine.path("own_reservation").has("lock_id")).isFalse();
            assertThat(mine.toString()).doesNotContain(own).doesNotContain(other);

            var inside = new ObjectMapper().readTree(send(app,
                "{\"x1\":2,\"z1\":2,\"x2\":10,\"z2\":10,\"lock_id\":\"" + own + "\"}").body());
            assertThat(inside.path("reservations").path("total").asInt()).isZero();
            assertThat(inside.path("own_reservation").path("covers_footprint").asBoolean()).isTrue();

            var stale = new ObjectMapper().readTree(send(app,
                "{\"x1\":2,\"z1\":2,\"x2\":10,\"z2\":10,\"lock_id\":\"nope\"}").body());
            assertThat(stale.path("own_reservation").path("status").asText()).isEqualTo("unknown_or_expired");
            assertThat(stale.path("reservations").path("total").asInt()).isEqualTo(1);

            // Surveying is read-only: it never renews the reservation.
            assertThat(locks.peek(own).get("expires_at")).isEqualTo(expiresBefore);
        } finally { app.stop(); }
    }

    private HttpResponse<String> send(Javalin app, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + "/api/world/blocks/survey"))
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }
}
