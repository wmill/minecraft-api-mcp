package ca.waltermiller.mcpapi.endpoints;

import java.util.List;
import java.util.ArrayList;
import net.minecraft.world.level.block.entity.SignTextSlot;
import ca.waltermiller.mcpapi.arealock.AreaLockService;
import ca.waltermiller.mcpapi.preview.BlockSink;
import ca.waltermiller.mcpapi.preview.WorldBlockSink;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CeilingHangingSignBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.StandingSignBlock;
import net.minecraft.world.level.block.WallHangingSignBlock;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.RotationSegment;
import net.minecraft.world.level.block.state.properties.StairsShape;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Core prefab operations that can be used both programmatically and by HTTP endpoints.
 * This class contains the business logic for prefab operations without Javalin Context dependencies.
 */
public class PrefabEndpointCore {
    static final int MIN_WORLD_Y = -64;
    static final int MAX_WORLD_Y = 320;
    static final int MAX_SIGN_LINES = 4;
    static final int MAX_SIGN_ROTATION = 15;

    private final AreaLockService locks;
    private final MinecraftServer server;
    private final org.slf4j.Logger logger;

    public PrefabEndpointCore(MinecraftServer server, org.slf4j.Logger logger) {
        this(server, logger, new AreaLockService());
    }

    public PrefabEndpointCore(MinecraftServer server, org.slf4j.Logger logger, AreaLockService locks) {
        this.locks = locks;
        this.server = server;
        this.logger = logger;
    }

    /**
     * Parses a compass direction string ("north"/"south"/"east"/"west", case-insensitive)
     * to a horizontal Direction, or null when missing or unrecognized.
     */
    static Direction parseHorizontalDirection(String value) {
        if (value == null) {
            return null;
        }
        return switch (value.toLowerCase()) {
            case "north" -> Direction.NORTH;
            case "south" -> Direction.SOUTH;
            case "east" -> Direction.EAST;
            case "west" -> Direction.WEST;
            default -> null;
        };
    }

    /**
     * Place door prefab
     */
    public CompletableFuture<DoorResult> placeDoor(DoorRequest request) {
        return placeDoor(request, null);
    }

    public CompletableFuture<DoorResult> placeDoor(DoorRequest request, String lockId) {
        CompletableFuture<DoorResult> future = new CompletableFuture<>();

        ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(request.world);

        ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
        if (world == null) {
            future.complete(new DoorResult(false, "Unknown world: " + worldKey, null, 0, null, null, false, 400));
            return future;
        }

        GuardedPlacement.submit(server::execute, locks, worldKey.identifier().toString(), lockId,
            () -> PlacementBounds.of(request), () -> placeDoorInto(new WorldBlockSink(world), request, worldKey), DoorResult::success, future);
        return future;
    }

    /**
     * Core door-placement logic. All validation + block writes happen here, against a sink.
     * Dry-run callers pass a recording sink so no world state is mutated.
     */
    public DoorResult placeDoorInto(BlockSink sink, DoorRequest request, ResourceKey<Level> worldKey) {
        if (request.width <= 0) {
            return new DoorResult(false, "Width must be positive", null, 0, null, null, false, 400);
        }

        Identifier blockId = Identifier.tryParse(request.block_type);
        if (blockId == null) {
            return new DoorResult(false, "Invalid block identifier", null, 0, null, null, false, 400);
        }

        Block block = BuiltInRegistries.BLOCK.getValue(blockId);
        if (!(block instanceof DoorBlock)) {
            return new DoorResult(false, "Block is not a door: " + request.block_type, null, 0, null, null, false, 400);
        }

        Direction facing = parseHorizontalDirection(request.facing);
        if (facing == null) {
            return new DoorResult(false, "Facing must be one of north, south, east, west", null, 0, null, null, false, 400);
        }

        DoorHingeSide hinge = "right".equalsIgnoreCase(request.hinge) ? DoorHingeSide.RIGHT : DoorHingeSide.LEFT;
        boolean open = Boolean.TRUE.equals(request.open);

        logger.info("Placing door prefab in world {} at ({}, {}, {}) facing {} width {}",
            worldKey.identifier(), request.start_x, request.start_y, request.start_z, facing, request.width);

        try {
            int doorsPlaced = 0;
            Direction lateral = facing.getClockWise();

            for (int i = 0; i < request.width; i++) {
                BlockPos basePos = new BlockPos(
                    request.start_x + lateral.getStepX() * i,
                    request.start_y,
                    request.start_z + lateral.getStepZ() * i
                );
                BlockPos upperPos = basePos.above();
                DoorHingeSide currentHinge = hinge;
                if (request.double_doors && i % 2 == 1) {
                    currentHinge = hinge == DoorHingeSide.RIGHT ? DoorHingeSide.LEFT : DoorHingeSide.RIGHT;
                }

                sink.setBlockState(basePos, Blocks.AIR.defaultBlockState());
                sink.setBlockState(upperPos, Blocks.AIR.defaultBlockState());

                BlockState lowerState = block.defaultBlockState()
                    .setValue(BlockStateProperties.HORIZONTAL_FACING, facing)
                    .setValue(BlockStateProperties.DOOR_HINGE, currentHinge)
                    .setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER)
                    .setValue(BlockStateProperties.OPEN, open)
                    .setValue(BlockStateProperties.POWERED, false);

                BlockState upperState = block.defaultBlockState()
                    .setValue(BlockStateProperties.HORIZONTAL_FACING, facing)
                    .setValue(BlockStateProperties.DOOR_HINGE, currentHinge)
                    .setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER)
                    .setValue(BlockStateProperties.OPEN, open)
                    .setValue(BlockStateProperties.POWERED, false);

                sink.setBlockState(basePos, lowerState);
                sink.setBlockState(upperPos, upperState);
                doorsPlaced++;
            }

            return new DoorResult(true, null, worldKey.identifier().toString(), doorsPlaced, facing.getSerializedName(), hinge == DoorHingeSide.RIGHT ? "right" : "left", open);
        } catch (Exception e) {
            logger.error("Error placing door prefab", e);
            return new DoorResult(false, "Exception during door placement: " + e.getMessage(), null, 0, null, null, false);
        }
    }

    /**
     * Place stairs prefab
     */
    public CompletableFuture<StairResult> placeStairs(StairRequest request) {
        return placeStairs(request, null);
    }

    public CompletableFuture<StairResult> placeStairs(StairRequest request, String lockId) {
        CompletableFuture<StairResult> future = new CompletableFuture<>();

        ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(request.world);

        ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
        if (world == null) {
            future.complete(new StairResult(false, "Unknown world: " + worldKey, null, 0, null, false, 400));
            return future;
        }

        GuardedPlacement.submit(server::execute, locks, worldKey.identifier().toString(), lockId,
            () -> PlacementBounds.of(request), () -> placeStairsInto(new WorldBlockSink(world), request, worldKey), StairResult::success, future);
        return future;
    }

    public StairResult placeStairsInto(BlockSink sink, StairRequest request, ResourceKey<Level> worldKey) {
        Identifier blockId = Identifier.tryParse(request.block_type);
        if (blockId == null) {
            return new StairResult(false, "Invalid block identifier", null, 0, null, false, 400);
        }
        Identifier stairId = Identifier.tryParse(request.stair_type);
        if (stairId == null) {
            return new StairResult(false, "Invalid stair block identifier", null, 0, null, false, 400);
        }

        Block baseBlock = BuiltInRegistries.BLOCK.getValue(blockId);
        Block stairBlock = BuiltInRegistries.BLOCK.getValue(stairId);
        if (!(stairBlock instanceof StairBlock)) {
            return new StairResult(false, "Block is not a stair: " + request.stair_type, null, 0, null, false, 400);
        }

        Direction staircaseDirection = parseHorizontalDirection(request.staircase_direction);
        if (staircaseDirection == null) {
            return new StairResult(false, "staircase_direction must be one of north, south, east, west", null, 0, null, false, 400);
        }

        logger.info("Placing stair prefab in world {} from ({}, {}, {}) to ({}, {}, {}) staircase_direction {}",
            worldKey.identifier(), request.start_x, request.start_y, request.start_z, request.end_x, request.end_y, request.end_z, staircaseDirection);

        try {
            int blocksPlaced = buildStaircase(sink, request, baseBlock, stairBlock, staircaseDirection);
            return new StairResult(true, null, worldKey.identifier().toString(), blocksPlaced, staircaseDirection.getSerializedName(), request.fill_support);
        } catch (Exception e) {
            logger.error("Error placing stair prefab", e);
            return new StairResult(false, "Exception during stair placement: " + e.getMessage(), null, 0, null, false);
        }
    }

    /**
     * Place window pane wall prefab
     */
    public CompletableFuture<WindowPaneResult> placeWindowPane(WindowPaneRequest request) {
        return placeWindowPane(request, null);
    }

    public CompletableFuture<WindowPaneResult> placeWindowPane(WindowPaneRequest request, String lockId) {
        CompletableFuture<WindowPaneResult> future = new CompletableFuture<>();

        ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(request.world);

        ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
        if (world == null) {
            future.complete(new WindowPaneResult(false, "Unknown world: " + worldKey, null, 0, null, false, 400));
            return future;
        }

        GuardedPlacement.submit(server::execute, locks, worldKey.identifier().toString(), lockId,
            () -> PlacementBounds.of(request), () -> placeWindowPaneInto(new WorldBlockSink(world), request, worldKey), WindowPaneResult::success, future);
        return future;
    }

    public WindowPaneResult placeWindowPaneInto(BlockSink sink, WindowPaneRequest request, ResourceKey<Level> worldKey) {
        if (request.height <= 0) {
            return new WindowPaneResult(false, "Height must be positive", null, 0, null, false, 400);
        }

        Identifier blockId = Identifier.tryParse(request.block_type);
        if (blockId == null) {
            return new WindowPaneResult(false, "Invalid block identifier", null, 0, null, false, 400);
        }

        Block block = BuiltInRegistries.BLOCK.getValue(blockId);
        if (!(block instanceof IronBarsBlock)) {
            return new WindowPaneResult(false, "Block is not a pane block: " + request.block_type, null, 0, null, false, 400);
        }

        boolean isEastWest = request.start_z == request.end_z;
        boolean isNorthSouth = request.start_x == request.end_x;

        if (!isEastWest && !isNorthSouth) {
            return new WindowPaneResult(false, "Window pane wall must be aligned north-south or east-west", null, 0, null, false, 400);
        }

        logger.info("Placing window pane wall in world {} from ({}, {}, {}) to ({}, {}, {}) height {}",
            worldKey.identifier(), request.start_x, request.start_y, request.start_z, request.end_x, request.start_y + request.height - 1, request.end_z, request.height);

        try {
            int panesPlaced = buildWindowPaneWall(sink, request, block);
            return new WindowPaneResult(true, null, worldKey.identifier().toString(), panesPlaced, isEastWest ? "east-west" : "north-south", request.waterlogged);
        } catch (Exception e) {
            logger.error("Error placing window pane wall", e);
            return new WindowPaneResult(false, "Exception during window pane placement: " + e.getMessage(), null, 0, null, false);
        }
    }

    /**
     * Place torch prefab
     */
    public CompletableFuture<TorchResult> placeTorch(TorchRequest request) {
        return placeTorch(request, null);
    }

    public CompletableFuture<TorchResult> placeTorch(TorchRequest request, String lockId) {
        CompletableFuture<TorchResult> future = new CompletableFuture<>();

        ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(request.world);

        ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
        if (world == null) {
            future.complete(new TorchResult(false, "Unknown world: " + worldKey, null, null, null, false, null, 400));
            return future;
        }

        GuardedPlacement.submit(server::execute, locks, worldKey.identifier().toString(), lockId,
            () -> PlacementBounds.of(request), () -> placeTorchInto(new WorldBlockSink(world), request, worldKey), TorchResult::success, future);
        return future;
    }

    public TorchResult placeTorchInto(BlockSink sink, TorchRequest request, ResourceKey<Level> worldKey) {
        Identifier blockId = Identifier.tryParse(request.block_type);
        if (blockId == null) {
            return new TorchResult(false, "Invalid block identifier", null, null, null, false, null, 400);
        }

        Block block = BuiltInRegistries.BLOCK.getValue(blockId);
        String blockName = blockId.getPath();
        boolean isWallTorch = blockName.contains("wall_torch");

        logger.info("Placing torch in world {} at ({}, {}, {}) type {}",
            worldKey.identifier(), request.x, request.y, request.z, request.block_type);

        try {
            BlockPos pos = new BlockPos(request.x, request.y, request.z);
            BlockState torchState;

            if (isWallTorch) {
                Direction facing = null;

                if (request.facing != null && !request.facing.isEmpty()) {
                    facing = parseHorizontalDirection(request.facing);

                    if (facing == null) {
                        return new TorchResult(false, "Invalid facing direction. Must be north, south, east, or west", null, null, null, false, null, 400);
                    }

                    BlockPos attachPos = pos.relative(facing.getOpposite());
                    if (!sink.getBlockState(attachPos).isRedstoneConductor(sink.world(), attachPos)) {
                        logger.error("No solid block to attach wall torch to in " + facing.getOpposite().getSerializedName() + " direction, doing it anyways.");
                    }
                } else {
                    Direction[] directions = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
                    for (Direction dir : directions) {
                        BlockPos attachPos = pos.relative(dir);
                        if (sink.getBlockState(attachPos).isRedstoneConductor(sink.world(), attachPos)) {
                            facing = dir.getOpposite(); // a torch faces away from its wall
                            break;
                        }
                    }

                    if (facing == null) {
                        return new TorchResult(false, "No adjacent solid block found to attach wall torch. Please specify facing or provide a wall.", null, null, null, false, null, 400);
                    }
                }

                torchState = block.defaultBlockState()
                    .setValue(BlockStateProperties.HORIZONTAL_FACING, facing);

                sink.setBlockState(pos, torchState);

                Map<String, Integer> position = Map.of("x", request.x, "y", request.y, "z", request.z);
                return new TorchResult(true, null, worldKey.identifier().toString(), request.block_type, position, true, facing.getSerializedName());
            } else {
                torchState = block.defaultBlockState();
                sink.setBlockState(pos, torchState);

                Map<String, Integer> position = Map.of("x", request.x, "y", request.y, "z", request.z);
                return new TorchResult(true, null, worldKey.identifier().toString(), request.block_type, position, false, null);
            }
        } catch (Exception e) {
            logger.error("Error placing torch", e);
            return new TorchResult(false, "Exception during torch placement: " + e.getMessage(), null, null, null, false, null);
        }
    }

    /**
     * Place sign prefab
     */
    public CompletableFuture<SignResult> placeSign(SignRequest request) {
        return placeSign(request, null);
    }

    public CompletableFuture<SignResult> placeSign(SignRequest request, String lockId) {
        CompletableFuture<SignResult> future = new CompletableFuture<>();

        ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(request.world);

        ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
        if (world == null) {
            future.complete(new SignResult(false, "Unknown world: " + worldKey, null, null, null, null, null, null, false, 400));
            return future;
        }

        GuardedPlacement.submit(server::execute, locks, worldKey.identifier().toString(), lockId,
            () -> PlacementBounds.of(request), () -> placeSignInto(new WorldBlockSink(world), request, worldKey), SignResult::success, future);
        return future;
    }

    public SignResult placeSignInto(BlockSink sink, SignRequest request, ResourceKey<Level> worldKey) {
        Identifier blockId = Identifier.tryParse(request.block_type);
        if (blockId == null) {
            return new SignResult(false, "Invalid block identifier", null, null, null, null, null, null, false, 400);
        }

        Block block = BuiltInRegistries.BLOCK.getValue(blockId);
        boolean isWallHangingSign = block instanceof WallHangingSignBlock;
        boolean isWallSign = block instanceof WallSignBlock || isWallHangingSign;
        boolean isCeilingHangingSign = block instanceof CeilingHangingSignBlock;

        if (!isWallSign && !isCeilingHangingSign && !(block instanceof StandingSignBlock)) {
            return new SignResult(false, "Block is not a sign: " + request.block_type, null, null, null, null, null, null, false, 400);
        }

        if (request.front_lines != null && request.front_lines.length > MAX_SIGN_LINES) {
            return new SignResult(false, "Front text can have maximum " + MAX_SIGN_LINES + " lines", null, null, null, null, null, null, false, 400);
        }
        if (request.back_lines != null && request.back_lines.length > MAX_SIGN_LINES) {
            return new SignResult(false, "Back text can have maximum " + MAX_SIGN_LINES + " lines", null, null, null, null, null, null, false, 400);
        }

        logger.info("Placing sign in world {} at ({}, {}, {}) type {}",
            worldKey.identifier(), request.x, request.y, request.z, request.block_type);

        try {
            BlockPos pos = new BlockPos(request.x, request.y, request.z);
            BlockState signState;

            if (isWallSign) {
                Direction facing = null;

                if (request.facing != null && !request.facing.isEmpty()) {
                    facing = parseHorizontalDirection(request.facing);

                    if (facing == null) {
                        return new SignResult(false, "Invalid facing direction. Must be north, south, east, or west", null, null, null, null, null, null, false, 400);
                    }
                } else {
                    Direction[] directions = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
                    for (Direction dir : directions) {
                        BlockPos attachPos = pos.relative(dir);
                        if (sink.getBlockState(attachPos).isRedstoneConductor(sink.world(), attachPos)) {
                            // A sign faces away from its wall; a hanging sign's bracket meets the wall sideways
                            facing = isWallHangingSign ? dir.getClockWise() : dir.getOpposite();
                            break;
                        }
                    }

                    if (facing == null) {
                        facing = Direction.NORTH;
                        logger.warn("No adjacent solid block found for wall sign, defaulting to north");
                    }
                }

                signState = block.defaultBlockState()
                    .setValue(BlockStateProperties.HORIZONTAL_FACING, facing);

                sink.setBlockState(pos, signState);
                applySignText(sink, pos, request);

                Map<String, Integer> position = Map.of("x", request.x, "y", request.y, "z", request.z);
                return new SignResult(true, null, worldKey.identifier().toString(), position, request.block_type, isWallHangingSign ? "wall_hanging" : "wall", facing.getSerializedName(), null, request.glowing != null ? request.glowing : false);
            } else {
                int rotation = request.rotation != null ? request.rotation : 0;
                rotation = Math.max(0, Math.min(MAX_SIGN_ROTATION, rotation));

                signState = block.defaultBlockState()
                    .setValue(BlockStateProperties.ROTATION_16, rotation);
                if (isCeilingHangingSign) {
                    signState = signState.setValue(BlockStateProperties.ATTACHED, chainsMeetInMiddle(sink, pos, rotation));
                }

                sink.setBlockState(pos, signState);
                applySignText(sink, pos, request);

                Map<String, Integer> position = Map.of("x", request.x, "y", request.y, "z", request.z);
                return new SignResult(true, null, worldKey.identifier().toString(), position, request.block_type, isCeilingHangingSign ? "hanging" : "standing", null, rotation, request.glowing != null ? request.glowing : false);
            }
        } catch (Exception e) {
            logger.error("Error placing sign", e);
            return new SignResult(false, "Exception during sign placement: " + e.getMessage(), null, null, null, null, null, null, false);
        }
    }

    /**
     * The {@code attached} state vanilla picks for a ceiling hanging sign: two straight chains under a
     * full block or a parallel hanging sign, chains meeting in a V under anything narrower or when diagonal.
     */
    private static boolean chainsMeetInMiddle(BlockSink sink, BlockPos pos, int rotation) {
        Direction direction = RotationSegment.convertToDirection(rotation).orElse(null);
        if (direction == null) {
            return true;
        }
        BlockPos abovePos = pos.above();
        BlockState above = sink.getBlockState(abovePos);
        if (above.getBlock() instanceof WallHangingSignBlock) {
            return above.getValue(WallHangingSignBlock.FACING).getAxis() != direction.getAxis();
        }
        if (above.getBlock() instanceof CeilingHangingSignBlock) {
            return RotationSegment.convertToDirection(above.getValue(CeilingHangingSignBlock.ROTATION))
                .map(other -> other.getAxis() != direction.getAxis()).orElse(true);
        }
        return !Block.isFaceFull(above.getCollisionShape(sink.world(), abovePos), Direction.DOWN);
    }

    void applySignText(BlockSink sink, BlockPos pos, SignRequest request) {
        // A preview can target an existing sign; never mutate that block entity.
        if (!(sink instanceof WorldBlockSink)) return;
        BlockEntity blockEntity = sink.world().getBlockEntity(pos);
        if (!(blockEntity instanceof SignBlockEntity signBlockEntity)) {
            return;
        }
        if (request.front_lines != null && request.front_lines.length > 0) {
            signBlockEntity.setText(createSignText(request.front_lines, request.glowing), SignTextSlot.FRONT);
        }
        if (request.back_lines != null && request.back_lines.length > 0) {
            signBlockEntity.setText(createSignText(request.back_lines, request.glowing), SignTextSlot.BACK);
        }
        signBlockEntity.setChanged();
    }

    /**
     * Place ladder prefab
     */
    public CompletableFuture<LadderResult> placeLadder(LadderRequest request) {
        return placeLadder(request, null);
    }

    public CompletableFuture<LadderResult> placeLadder(LadderRequest request, String lockId) {
        CompletableFuture<LadderResult> future = new CompletableFuture<>();

        ResourceKey<Level> worldKey = WorldResolver.resolveWorldKey(request.world);

        ServerLevel world = worldKey != null ? server.getLevel(worldKey) : null;
        if (world == null) {
            future.complete(new LadderResult(false, "Unknown world: " + worldKey, null, 0, null, null, null, 400));
            return future;
        }

        GuardedPlacement.submit(server::execute, locks, worldKey.identifier().toString(), lockId,
            () -> PlacementBounds.of(request), () -> placeLadderInto(new WorldBlockSink(world), request, worldKey), LadderResult::success, future);
        return future;
    }

    public LadderResult placeLadderInto(BlockSink sink, LadderRequest request, ResourceKey<Level> worldKey) {
        if (request.height <= 0) {
            return new LadderResult(false, "Height must be positive", null, 0, null, null, null, 400);
        }

        Identifier blockId = Identifier.tryParse(request.block_type);
        if (blockId == null) {
            return new LadderResult(false, "Invalid block identifier", null, 0, null, null, null, 400);
        }

        Block block = BuiltInRegistries.BLOCK.getValue(blockId);
        if (!(block instanceof LadderBlock)) {
            return new LadderResult(false, "Block is not a ladder: " + request.block_type, null, 0, null, null, null, 400);
        }

        if (request.y < MIN_WORLD_Y || request.y > MAX_WORLD_Y) {
            return new LadderResult(false, "Y coordinate out of world bounds (" + MIN_WORLD_Y + " to " + MAX_WORLD_Y + ")", null, 0, null, null, null, 400);
        }

        int maxHeight = MAX_WORLD_Y - request.y + 1;
        int actualHeight = Math.min(request.height, maxHeight);

        logger.info("Placing ladder prefab in world {} at ({}, {}, {}) height {} block_type {}",
            worldKey.identifier(), request.x, request.y, request.z, actualHeight, request.block_type);

        try {
            int blocksPlaced = 0;
            Direction facing = null;

            if (request.facing != null && !request.facing.isEmpty()) {
                facing = parseHorizontalDirection(request.facing);

                if (facing == null) {
                    return new LadderResult(false, "Invalid facing direction. Must be north, south, east, or west", null, 0, null, null, null, 400);
                }

                if (!validateLadderAttachment(sink, request.x, request.y, request.z, actualHeight, facing)) {
                    logger.warn("Specified facing direction {} has poor attachment, but proceeding as requested", facing.getSerializedName());
                }
            } else {
                facing = findOptimalLadderFacing(sink, request.x, request.y, request.z, actualHeight);

                if (facing == null) {
                    facing = applyLadderFallbackLogic(sink, request.x, request.y, request.z, actualHeight);
                    if (facing == null) {
                        return new LadderResult(false, "No suitable attachment found for ladder placement. Consider specifying a facing direction or providing adjacent solid blocks.", null, 0, null, null, null, 400);
                    }
                    logger.info("Using fallback facing direction {} for ladder placement", facing.getSerializedName());
                }
            }

            for (int i = 0; i < actualHeight; i++) {
                BlockPos pos = new BlockPos(request.x, request.y + i, request.z);

                if (!checkSolidBlockInDirection(sink, pos, facing)) {
                    logger.warn("No solid block to attach ladder at height {} in {} direction, placing anyway", i, facing.getSerializedName());
                }

                BlockState ladderState = block.defaultBlockState()
                    .setValue(BlockStateProperties.HORIZONTAL_FACING, facing);

                sink.setBlockState(pos, ladderState);
                blocksPlaced++;
            }

            Map<String, Integer> startPosition = Map.of("x", request.x, "y", request.y, "z", request.z);
            Map<String, Integer> endPosition = Map.of("x", request.x, "y", request.y + actualHeight - 1, "z", request.z);

            return new LadderResult(true, null, worldKey.identifier().toString(), blocksPlaced, facing.getSerializedName(), startPosition, endPosition);
        } catch (Exception e) {
            logger.error("Error placing ladder prefab", e);
            return new LadderResult(false, "Exception during ladder placement: " + e.getMessage(), null, 0, null, null, null);
        }
    }

    // Ladder attachment validation helper methods

    private boolean checkSolidBlockInDirection(BlockSink sink, BlockPos pos, Direction facing) {
        BlockPos attachPos = pos.relative(facing);
        return sink.getBlockState(attachPos).isRedstoneConductor(sink.world(), attachPos);
    }

    private boolean validateLadderAttachment(BlockSink sink, int x, int y, int z, int height, Direction facing) {
        int attachmentCount = 0;
        for (int i = 0; i < height; i++) {
            BlockPos pos = new BlockPos(x, y + i, z);
            if (checkSolidBlockInDirection(sink, pos, facing)) {
                attachmentCount++;
            }
        }
        return (double) attachmentCount / height >= 0.5;
    }

    private Direction findOptimalLadderFacing(BlockSink sink, int x, int y, int z, int height) {
        Direction[] directions = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
        Direction bestFacing = null;
        int bestAttachmentCount = 0;

        for (Direction dir : directions) {
            int attachmentCount = 0;
            for (int i = 0; i < height; i++) {
                BlockPos pos = new BlockPos(x, y + i, z);
                if (checkSolidBlockInDirection(sink, pos, dir)) {
                    attachmentCount++;
                }
            }

            if (attachmentCount > bestAttachmentCount) {
                bestAttachmentCount = attachmentCount;
                bestFacing = dir;
            }
        }

        return bestAttachmentCount > 0 ? bestFacing : null;
    }

    private Direction applyLadderFallbackLogic(BlockSink sink, int x, int y, int z, int height) {
        Direction[] directions = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};

        for (Direction dir : directions) {
            for (int i = 0; i < height; i++) {
                BlockPos pos = new BlockPos(x, y + i, z);
                if (checkSolidBlockInDirection(sink, pos, dir)) {
                    logger.info("Fallback: Found minimal attachment in {} direction", dir.getSerializedName());
                    return dir;
                }
            }
        }

        for (Direction dir : directions) {
            BlockPos basePos = new BlockPos(x, y, z);
            if (checkSolidBlockInDirection(sink, basePos, dir)) {
                logger.info("Fallback: Found base-level attachment in {} direction", dir.getSerializedName());
                return dir;
            }
        }

        for (Direction dir : directions) {
            BlockPos basePos = new BlockPos(x, y, z);
            BlockPos extendedPos = basePos.relative(dir).relative(dir);
            if (sink.getBlockState(extendedPos).isRedstoneConductor(sink.world(), extendedPos)) {
                logger.info("Fallback: Found extended attachment in {} direction", dir.getSerializedName());
                return dir;
            }
        }

        return null;
    }

    // Helper methods
    private int buildStaircase(BlockSink sink, StairRequest req, Block baseBlock, Block stairBlock, Direction staircaseDirection) {
        int blocksPlaced = 0;
        
        // Calculate 3D line from start to end
        Direction.Axis axis = staircaseDirection.getAxis();
        int deltaAxis = axis == Direction.Axis.X
            ? req.end_x - req.start_x
            : req.end_z - req.start_z;
        int deltaY = req.end_y - req.start_y;

        int dx = axis == Direction.Axis.X ? Math.abs(deltaAxis) : 0;
        int dy = Math.abs(deltaY);
        int dz = axis == Direction.Axis.Z ? Math.abs(deltaAxis) : 0;

        Direction horizontalDirection;
        if (axis == Direction.Axis.X) {
            horizontalDirection = deltaAxis == 0
                ? staircaseDirection
                : (deltaAxis > 0 ? Direction.EAST : Direction.WEST);
        } else {
            horizontalDirection = deltaAxis == 0
                ? staircaseDirection
                : (deltaAxis > 0 ? Direction.SOUTH : Direction.NORTH);
        }

        Direction stairBlockFacing = deltaY >= 0
            ? horizontalDirection
            : horizontalDirection.getOpposite();

        // Calculate width from bounding box perpendicular to staircase axis
        int width = axis == Direction.Axis.X
            ? Math.abs(req.end_z - req.start_z) + 1
            : Math.abs(req.end_x - req.start_x) + 1;
        int baseX = Math.min(req.start_x, req.end_x);
        int baseZ = Math.min(req.start_z, req.end_z);
        
        // Use 3D Bresenham-like algorithm
        int x = req.start_x;
        int y = req.start_y;
        int z = req.start_z;
        if (axis == Direction.Axis.X) {
            z = baseZ;
        } else {
            x = baseX;
        }
        int maxSteps = Math.max(Math.max(dx, dy), dz);
        
        int prevY = y;
        for (int i = 0; i <= maxSteps; i++) {
            int nextX = x;
            int nextY = y;
            int nextZ = z;
            if (i < maxSteps) {
                double progress = (double)(i + 1) / maxSteps;
                if (axis == Direction.Axis.X) {
                    nextX = req.start_x + (int)Math.round((req.end_x - req.start_x) * progress);
                    nextZ = baseZ;
                } else {
                    nextX = baseX;
                    nextZ = req.start_z + (int)Math.round((req.end_z - req.start_z) * progress);
                }
                nextY = req.start_y + (int)Math.round((req.end_y - req.start_y) * progress);
            }
            
            // Place a line of blocks across the width
            for (int w = 0; w < width; w++) {
                BlockPos currentPos = axis == Direction.Axis.X
                    ? new BlockPos(x, y, baseZ + w)
                    : new BlockPos(baseX + w, y, z);
                
                // Clear space above for walking (4 blocks)
                sink.setBlockState(currentPos.above(), Blocks.AIR.defaultBlockState());
                sink.setBlockState(currentPos.above(2), Blocks.AIR.defaultBlockState());
                sink.setBlockState(currentPos.above(3), Blocks.AIR.defaultBlockState());
                sink.setBlockState(currentPos.above(4), Blocks.AIR.defaultBlockState());

                boolean useStair = (i == 0) ? (nextY != y) : (y != prevY);

                if (useStair) {
                    BlockState stairState = stairBlock.defaultBlockState()
                        .setValue(BlockStateProperties.HORIZONTAL_FACING, stairBlockFacing)
                        .setValue(BlockStateProperties.HALF, Half.BOTTOM)
                        .setValue(BlockStateProperties.STAIRS_SHAPE, StairsShape.STRAIGHT);
                    sink.setBlockState(currentPos, stairState);
                } else {
                    sink.setBlockState(currentPos, baseBlock.defaultBlockState());
                }
                blocksPlaced++;

                if (req.fill_support) {
                    BlockPos fillPos = currentPos.below();
                    int minY = Math.min(req.start_y, req.end_y) - 1;
                    while (fillPos.getY() >= minY && sink.getBlockState(fillPos).isAir()) {
                        sink.setBlockState(fillPos, baseBlock.defaultBlockState());
                        blocksPlaced++;
                        fillPos = fillPos.below();
                    }
                }
            }
            
            // Advance to next position using 3D line interpolation
            prevY = y;
            x = nextX;
            y = nextY;
            z = nextZ;
        }
        
        return blocksPlaced;
    }

    private int buildWindowPaneWall(BlockSink sink, WindowPaneRequest req, Block paneBlock) {
        int panesPlaced = 0;

        int wallWidth = Math.abs(req.end_x - req.start_x) + Math.abs(req.end_z - req.start_z) + 1;
        boolean isEastWest = req.start_z == req.end_z;

        for (int y = 0; y < req.height; y++) {
            for (int i = 0; i < wallWidth; i++) {
                BlockPos pos;
                if (isEastWest) {
                    int x = Math.min(req.start_x, req.end_x) + i;
                    pos = new BlockPos(x, req.start_y + y, req.start_z);
                } else {
                    int z = Math.min(req.start_z, req.end_z) + i;
                    pos = new BlockPos(req.start_x, req.start_y + y, z);
                }

                boolean north = shouldConnectNorth(sink, pos, paneBlock);
                boolean south = shouldConnectSouth(sink, pos, paneBlock);
                boolean east = shouldConnectEast(sink, pos, paneBlock);
                boolean west = shouldConnectWest(sink, pos, paneBlock);

                BlockState paneState = paneBlock.defaultBlockState()
                    .setValue(BlockStateProperties.NORTH, north)
                    .setValue(BlockStateProperties.SOUTH, south)
                    .setValue(BlockStateProperties.EAST, east)
                    .setValue(BlockStateProperties.WEST, west)
                    .setValue(BlockStateProperties.WATERLOGGED, req.waterlogged);

                sink.setBlockState(pos, paneState);
                panesPlaced++;
            }
        }

        return panesPlaced;
    }

    private boolean shouldConnectNorth(BlockSink sink, BlockPos pos, Block paneBlock) {
        BlockPos northPos = pos.north();
        BlockState northState = sink.getBlockState(northPos);
        return northState.getBlock() == paneBlock || northState.isRedstoneConductor(sink.world(), northPos);
    }

    private boolean shouldConnectSouth(BlockSink sink, BlockPos pos, Block paneBlock) {
        BlockPos southPos = pos.south();
        BlockState southState = sink.getBlockState(southPos);
        return southState.getBlock() == paneBlock || southState.isRedstoneConductor(sink.world(), southPos);
    }

    private boolean shouldConnectEast(BlockSink sink, BlockPos pos, Block paneBlock) {
        BlockPos eastPos = pos.east();
        BlockState eastState = sink.getBlockState(eastPos);
        return eastState.getBlock() == paneBlock || eastState.isRedstoneConductor(sink.world(), eastPos);
    }

    private boolean shouldConnectWest(BlockSink sink, BlockPos pos, Block paneBlock) {
        BlockPos westPos = pos.west();
        BlockState westState = sink.getBlockState(westPos);
        return westState.getBlock() == paneBlock || westState.isRedstoneConductor(sink.world(), westPos);
    }

    private SignText createSignText(String[] lines, Boolean glowing) {
        // Exactly MAX_SIGN_LINES lines, padded with empty ones
        List<Component> textLines = new ArrayList<>(MAX_SIGN_LINES);
        for (int i = 0; i < MAX_SIGN_LINES; i++) {
            textLines.add(Component.literal(i < lines.length && lines[i] != null ? lines[i] : ""));
        }
        return new SignText(
            textLines,
            textLines, // filtered messages: same as the regular ones for now
            net.minecraft.world.item.DyeColor.BLACK, // default color
            glowing != null && glowing // hasGlowingText
        );
    }
}

// Result classes for core operations
record DoorResult(boolean success, String error, String world, int doors_placed, String facing, String hinge, boolean open, @com.fasterxml.jackson.annotation.JsonIgnore int failureStatus) implements OperationResult {
    DoorResult(boolean success, String error, String world, int doors_placed, String facing, String hinge, boolean open) { this(success, error, world, doors_placed, facing, hinge, open, 500); }
}
record StairResult(boolean success, String error, String world, int blocks_placed, String staircase_direction, boolean fill_support, @com.fasterxml.jackson.annotation.JsonIgnore int failureStatus) implements OperationResult {
    StairResult(boolean success, String error, String world, int blocks_placed, String staircase_direction, boolean fill_support) { this(success, error, world, blocks_placed, staircase_direction, fill_support, 500); }
}
record WindowPaneResult(boolean success, String error, String world, int panes_placed, String orientation, boolean waterlogged, @com.fasterxml.jackson.annotation.JsonIgnore int failureStatus) implements OperationResult {
    WindowPaneResult(boolean success, String error, String world, int panes_placed, String orientation, boolean waterlogged) { this(success, error, world, panes_placed, orientation, waterlogged, 500); }
}
record TorchResult(boolean success, String error, String world, String block_type, Map<String, Integer> position, boolean wall_mounted, String facing, @com.fasterxml.jackson.annotation.JsonIgnore int failureStatus) implements OperationResult {
    TorchResult(boolean success, String error, String world, String block_type, Map<String, Integer> position, boolean wall_mounted, String facing) { this(success, error, world, block_type, position, wall_mounted, facing, 500); }
}
record SignResult(boolean success, String error, String world, Map<String, Integer> position, String block_type, String sign_type, String facing, Integer rotation, boolean glowing, @com.fasterxml.jackson.annotation.JsonIgnore int failureStatus) implements OperationResult {
    SignResult(boolean success, String error, String world, Map<String, Integer> position, String block_type, String sign_type, String facing, Integer rotation, boolean glowing) { this(success, error, world, position, block_type, sign_type, facing, rotation, glowing, 500); }
}
record LadderResult(boolean success, String error, String world, int blocks_placed, String facing, Map<String, Integer> start_position, Map<String, Integer> end_position, @com.fasterxml.jackson.annotation.JsonIgnore int failureStatus) implements OperationResult {
    LadderResult(boolean success, String error, String world, int blocks_placed, String facing, Map<String, Integer> start_position, Map<String, Integer> end_position) { this(success, error, world, blocks_placed, facing, start_position, end_position, 500); }
}
