package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.TestServer;
import ca.waltermiller.mcpapi.access.PlayerAccessSearch.Box;
import ca.waltermiller.mcpapi.arealock.AreaBounds;
import ca.waltermiller.mcpapi.endpoints.RegionCaptureRequest.RegionException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class RegionCaptureEndpointTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID BUILD = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID REVERTED = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID NO_BOUNDS = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final byte[] NBT = {0x1f, (byte) 0x8b, 1, 2, 3};

    @Test void capturesCuboidsAndBuilds() throws Exception {
        List<AreaBounds> captured = new ArrayList<>();
        var reader = new RegionCaptureEndpoint.RegionReader() {
            @Override public List<Map<String, Integer>> missingChunks(AreaBounds bounds) {
                return bounds.max_x() > 1000 ? List.of(Map.of("x", 63, "z", 0)) : List.of();
            }
            @Override public byte[] capture(AreaBounds bounds) { captured.add(bounds); return NBT; }
            @Override public byte[] composite(AreaBounds bounds, CompoundTag template, RegionCaptureRequest.Proposal proposal) {
                throw new AssertionError("not a composite");
            }
        };
        var endpoint = new java.util.concurrent.atomic.AtomicReference<RegionCaptureEndpoint>();
        var app = TestServer.start(routes -> {
            endpoint.set(new RegionCaptureEndpoint(routes, Runnable::run, name -> {
                if (name != null && !name.equals("minecraft:overworld")) throw new RegionException(400, "invalid_request", "Unknown world");
                return new RegionCaptureEndpoint.WorldRegion("minecraft:overworld", -64, 319, reader);
            }, 10_000));
        });
        try {

            var ok = get(app, "x1=0&y1=60&z1=0&x2=9&y2=69&z2=9");
            assertThat(ok.statusCode()).isEqualTo(200);
            assertThat(ok.body()).isEqualTo(NBT);
            assertThat(ok.headers().firstValue("X-Region-Origin")).contains("0,60,0");
            assertThat(ok.headers().firstValue("X-Region-Size")).contains("10,10,10");
            assertThat(ok.headers().firstValue("X-Region-World")).contains("minecraft:overworld");
            assertThat(ok.headers().firstValue("X-Build-Removed")).isEmpty();

            assertError(get(app, "x1=0&y1=60&z1=0&x2=99&y2=69&z2=99"), 400, "region_too_large");
            assertError(get(app, "x1=1001&y1=60&z1=0&x2=1002&y2=61&z2=1"), 409, "chunks_not_loaded");
            assertError(get(app, "x1=0&y1=60&z1=0&x2=1&y2=61&z2=1&world=nowhere"), 400, "invalid_request");
            assertError(get(app, "x1=0"), 400, "invalid_request");

            String byBuild = "build_id=" + BUILD;
            assertError(get(app, byBuild), 503, "builds_unavailable");
            endpoint.get().setBuildLookup(id -> id.equals(BUILD)
                ? Optional.of(new AccessCheckEndpoint.BuildArea("minecraft:overworld", false, new Box(0, 64, 0, 9, 70, 9)))
                : id.equals(REVERTED) ? Optional.of(new AccessCheckEndpoint.BuildArea("minecraft:overworld", true, new Box(0, 64, 0, 1, 64, 1)))
                : id.equals(NO_BOUNDS) ? Optional.of(new AccessCheckEndpoint.BuildArea("minecraft:overworld", false, null))
                : Optional.empty());
            var build = get(app, byBuild + "&margin=2&below=1&above=1");
            assertThat(build.statusCode()).isEqualTo(200);
            assertThat(captured.getLast()).isEqualTo(new AreaBounds(-2, 63, -2, 11, 71, 11));
            assertThat(build.headers().firstValue("X-Build-Removed")).contains("false");
            assertThat(get(app, "build_id=" + REVERTED).headers().firstValue("X-Build-Removed")).contains("true");
            assertError(get(app, "build_id=" + NO_BOUNDS), 400, "build_has_no_bounds");
            assertError(get(app, "build_id=" + UUID.randomUUID()), 404, "build_not_found");
            assertError(get(app, byBuild + "&world=minecraft:the_nether"), 400, "invalid_request");
        } finally { app.stop(); }
    }

    @Test void compositesAProposedPlacement() throws Exception {
        List<Object[]> calls = new ArrayList<>();
        var reader = new RegionCaptureEndpoint.RegionReader() {
            @Override public List<Map<String, Integer>> missingChunks(AreaBounds bounds) {
                return bounds.min_x() < -1000 ? List.of(Map.of("x", -63, "z", 0)) : List.of();
            }
            @Override public byte[] capture(AreaBounds bounds) { throw new AssertionError("not a capture"); }
            @Override public byte[] composite(AreaBounds bounds, CompoundTag template, RegionCaptureRequest.Proposal proposal) {
                calls.add(new Object[] {bounds, template, proposal});
                return NBT;
            }
            @Override public int surfaceTop(AreaBounds bounds) { return bounds.min_x() == 50 ? 120 : 75; }
        };
        var app = TestServer.start(routes -> new RegionCaptureEndpoint(routes, Runnable::run,
            name -> new RegionCaptureEndpoint.WorldRegion("minecraft:overworld", -64, 319, reader), 100_000));
        try {
            byte[] template = template(3, 2, 2);

            var ok = post(app, template, Map.of("x", "10", "y", "64", "z", "20", "rotation", "clockwise_90"));
            assertThat(ok.statusCode()).isEqualTo(200);
            assertThat(ok.body()).isEqualTo(NBT);
            // CLOCKWISE_90 of a 3x2 footprint at (10, 20) covers x 9..10, z 20..22 (PlacementBounds.structure).
            assertThat(ok.headers().firstValue("X-Proposed-Bounds")).contains("9,64,20,10,65,22");
            assertThat(ok.headers().firstValue("X-Region-Origin")).contains("3,61,14");
            // A neighbour's roof at y 75 raises the default top (65 + 4) to include it.
            assertThat(calls.getLast()[0]).isEqualTo(new AreaBounds(3, 61, 14, 16, 75, 28));
            assertThat(((CompoundTag) calls.getLast()[1]).getListOrEmpty("size").getIntOr(0, 0)).isEqualTo(3);
            assertThat(((RegionCaptureRequest.Proposal) calls.getLast()[2]).rotation()).isEqualTo("CLOCKWISE_90");
            var explicit = post(app, template, Map.of("x", "10", "y", "64", "z", "20", "rotation", "clockwise_90", "above", "4"));
            assertThat(explicit.headers().firstValue("X-Region-Size")).contains("14,9,15");
            // Raised by at most MAX_PADDING over the default top.
            post(app, template, Map.of("x", "56", "y", "64", "z", "20"));
            assertThat(((AreaBounds) calls.getLast()[0]).max_y()).isEqualTo(69 + RegionCaptureRequest.MAX_PADDING);

            var plain = post(app, template, Map.of("x", "0", "y", "64", "z", "0", "margin", "0", "below", "0", "above", "0"));
            assertThat(plain.headers().firstValue("X-Region-Size")).contains("3,2,2");

            assertError(post(app, template, Map.of("x", "0", "y", "64")), 400, "invalid_request");
            assertError(post(app, template, Map.of("x", "0", "y", "64", "z", "0", "rotation", "sideways")), 400, "invalid_request");
            assertError(post(app, template, Map.of("x", "0", "y", "64", "z", "0", "margin", "99")), 400, "invalid_request");
            assertError(post(app, template(1, 1, 0), Map.of("x", "0", "y", "64", "z", "0")), 400, "invalid_structure");
            assertError(post(app, new byte[] {1, 2, 3}, Map.of("x", "0", "y", "64", "z", "0")), 400, "invalid_structure");
            assertError(post(app, template(100, 100, 100), Map.of("x", "0", "y", "0", "z", "0")), 400, "region_too_large");
            assertError(post(app, template, Map.of("x", "-2000", "y", "64", "z", "0")), 409, "chunks_not_loaded");
            assertError(post(app, null, Map.of("x", "0", "y", "64", "z", "0")), 400, "invalid_request");
        } finally { app.stop(); }
    }

    private static byte[] template(int sx, int sy, int sz) throws Exception {
        var nbt = new CompoundTag();
        var size = new ListTag();
        for (int v : new int[] {sx, sy, sz}) size.add(IntTag.valueOf(v));
        nbt.put("size", size);
        var out = new ByteArrayOutputStream();
        NbtIo.writeCompressed(nbt, out);
        return out.toByteArray();
    }

    private static HttpResponse<byte[]> post(Javalin app, byte[] file, Map<String, String> form) throws Exception {
        String boundary = "----composite" + UUID.randomUUID();
        var body = new ByteArrayOutputStream();
        for (var field : form.entrySet()) {
            body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field.getKey() + "\"\r\n\r\n"
                + field.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        if (file != null) {
            body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"nbt_file\"; filename=\"s.nbt\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(file);
            body.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + RegionCaptureEndpoint.COMPOSITE_PATH))
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private static void assertError(HttpResponse<byte[]> response, int status, String code) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).path("code").asText()).isEqualTo(code);
    }

    private static HttpResponse<byte[]> get(Javalin app, String query) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + app.port() + RegionCaptureEndpoint.PATH + "?" + query))
            .GET().build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
    }
}
