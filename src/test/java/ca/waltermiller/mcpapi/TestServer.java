package ca.waltermiller.mcpapi;

import io.javalin.Javalin;
import io.javalin.config.RoutesConfig;
import java.util.function.Consumer;

/** Starts a real HTTP server for endpoint tests, with routes registered the way APIServer does. */
public final class TestServer {
    private TestServer() {}

    /** Listens on a free port; the caller stops it. */
    public static Javalin start(Consumer<RoutesConfig> routes) {
        return Javalin.create(config -> routes.accept(config.routes)).start(0);
    }
}
