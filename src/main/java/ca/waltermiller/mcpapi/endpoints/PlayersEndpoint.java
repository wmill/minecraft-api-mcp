package ca.waltermiller.mcpapi.endpoints;

import io.javalin.config.RoutesConfig;
import net.minecraft.server.MinecraftServer;


public class PlayersEndpoint extends APIEndpoint {
    public PlayersEndpoint(RoutesConfig routes, MinecraftServer server, org.slf4j.Logger logger) {
        super(routes, server, logger);
        init();
    }

    private void init() {
        routes.get("/api/world/players", ctx -> {
            PlayerInfo[] playerInfos = server.getPlayerList().getPlayers().stream()
                    .map(player -> new PlayerInfo(player.getName().getString(), player.getStringUUID(),
                            new Position(player.getX(), player.getY(), player.getZ()),
                            new Rotation(player.getYRot(), player.getXRot())))
                    .toArray(PlayerInfo[]::new);
            ctx.json(playerInfos);
        });
    }
}

record Position(double x, double y, double z) {
}

record Rotation(float yaw, float pitch) {
}

record PlayerInfo(String name, String uuid, Position position, Rotation rotation) {
}