package ca.waltermiller.mcpapi.endpoints;

import ca.waltermiller.mcpapi.arealock.AreaLockException;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import net.minecraft.server.MinecraftServer;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Predicate;

public class APIEndpoint {
    protected RoutesConfig routes;
    protected MinecraftServer server;
    protected org.slf4j.Logger LOGGER;

    public APIEndpoint(RoutesConfig routes, MinecraftServer server, org.slf4j.Logger logger) {
        this.routes = routes;
        this.server = server;
        this.LOGGER = logger;
    }

    /**
     * Waits for an async operation result and writes the standard JSON response:
     * the success body on success, otherwise {"error": ...} with 400 for validation
    * failures and 500 for everything else (including timeouts).
     */
    protected <T> void respond(Context ctx, CompletableFuture<T> future, int timeoutSeconds,
                               String operationName,
                               Predicate<T> success,
                               Function<T, String> error,
                               Function<T, Object> body) {
        if (ca.waltermiller.mcpapi.operation.OperationHttp.tracked(ctx)) {
            try {
                ca.waltermiller.mcpapi.operation.OperationHttp.respond(ctx, future, timeoutSeconds, result -> {
                    if (success.test(result)) return new ca.waltermiller.mcpapi.operation.OperationRegistry.Response(200, body.apply(result));
                    String message = error.apply(result);
                    return new ca.waltermiller.mcpapi.operation.OperationRegistry.Response(result instanceof OperationResult typed ? typed.failureStatus() : 500,
                        Map.of("error", message == null ? "Unknown error" : message));
                });
            } catch (Exception failure) {
                var response = ca.waltermiller.mcpapi.operation.OperationHttp.failure(failure);
                ctx.status(response.status()).json(response.body());
            }
            return;
        }
        try {
            T result = future.get(timeoutSeconds, TimeUnit.SECONDS);
            if (success.test(result)) {
                ctx.json(body.apply(result));
            } else {
                String message = error.apply(result);
                ctx.status(isClientError(message) ? 400 : 500)
                    .json(Map.of("error", message != null ? message : "Unknown error"));
            }
        } catch (TimeoutException e) {
            ctx.status(500).json(Map.of("error", "Timeout waiting for " + operationName));
        } catch (Exception e) {
            AreaLockException conflict = AreaLockException.find(e);
            if (conflict != null) {
                ctx.status(409).json(conflict.payload());
                return;
            }
            if (e.getCause() instanceof IllegalArgumentException invalid) {
                ctx.status(400).json(Map.of("error", invalid.getMessage()));
                return;
            }
            ctx.status(500).json(Map.of("error", "Unexpected error: " + e.getMessage()));
        }
    }

    /**
     * Heuristic for mapping operation error messages to HTTP status: errors caused by
     * bad request input get 400, everything else 500.
     */
    protected static boolean isClientError(String error) {
        if (error == null) {
            return false;
        }
        return error.startsWith("Invalid")
            || error.startsWith("Area too large")
            || error.startsWith("Box too large")
            || error.startsWith("Chunk size too large")
            || error.startsWith("Unknown world");
    }
}
