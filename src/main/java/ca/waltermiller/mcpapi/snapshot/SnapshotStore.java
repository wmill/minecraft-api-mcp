package ca.waltermiller.mcpapi.snapshot;

import ca.waltermiller.mcpapi.arealock.AreaBounds;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/** Pre-placement region snapshots on disk, one gzipped structure NBT file per build. */
public final class SnapshotStore {
    public static final long DEFAULT_MAX_VOLUME = 2_000_000L;

    private final Path dir;
    private final long maxVolume;
    private final UnaryOperator<CompoundTag> upgrade;

    public SnapshotStore(Path dir, long maxVolume) {
        this(dir, maxVolume, UnaryOperator.identity());
    }

    /** @param upgrade applied to everything read: files may predate the running Minecraft version */
    public SnapshotStore(Path dir, long maxVolume, UnaryOperator<CompoundTag> upgrade) {
        if (maxVolume <= 0) throw new IllegalArgumentException("BUILD_SNAPSHOT_MAX_VOLUME must be positive");
        this.dir = dir;
        this.maxVolume = maxVolume;
        this.upgrade = upgrade;
    }

    /** BUILD_SNAPSHOT_DIR (default {@code <runDir>/build-snapshots}) and BUILD_SNAPSHOT_MAX_VOLUME. */
    public static SnapshotStore fromEnvironment(Path runDir, UnaryOperator<CompoundTag> upgrade) {
        String dir = System.getenv("BUILD_SNAPSHOT_DIR");
        String volume = System.getenv("BUILD_SNAPSHOT_MAX_VOLUME");
        return new SnapshotStore(dir == null || dir.isBlank() ? runDir.resolve("build-snapshots") : Path.of(dir),
            volume == null || volume.isBlank() ? DEFAULT_MAX_VOLUME : Long.parseLong(volume.trim()), upgrade);
    }

    public long maxVolume() { return maxVolume; }

    public boolean fits(AreaBounds bounds) {
        return volume(bounds) <= maxVolume;
    }

    public static long volume(AreaBounds b) {
        return ((long) b.max_x() - b.min_x() + 1) * ((long) b.max_y() - b.min_y() + 1) * ((long) b.max_z() - b.min_z() + 1);
    }

    public void save(UUID buildId, CompoundTag snapshot) throws IOException {
        save(buildId, false, snapshot);
    }

    public void save(UUID buildId, boolean redo, CompoundTag snapshot) throws IOException {
        write(buildId, path(buildId, redo), snapshot);
    }

    private void write(UUID buildId, Path target, CompoundTag snapshot) throws IOException {
        Files.createDirectories(dir);
        Path temp = Files.createTempFile(dir, buildId + ".", ".tmp");
        try {
            NbtIo.writeCompressed(snapshot, temp);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * The structure as placed (before rotation, as uploaded), kept so verification and revision
     * still work after the source artifact is evicted from its compiler cache.
     */
    public void saveTemplate(UUID buildId, CompoundTag template) throws IOException {
        write(buildId, templatePath(buildId), template);
    }

    public Optional<CompoundTag> loadTemplate(UUID buildId) throws IOException {
        return read(templatePath(buildId));
    }

    public boolean templateExists(UUID buildId) {
        return Files.isRegularFile(templatePath(buildId));
    }

    private Path templatePath(UUID buildId) {
        return dir.resolve(buildId + ".template.nbt");
    }

    /**
     * A revision's base: its cuboid after the replaced build was cleared back to terrain and before
     * the revision was placed. Revising the revision again restores this, not its undo snapshot
     * (which holds the replaced build). Root placements have no base; their undo snapshot is the terrain.
     */
    public void saveBase(UUID buildId, CompoundTag base) throws IOException {
        write(buildId, basePath(buildId), base);
    }

    public Optional<CompoundTag> loadBase(UUID buildId) throws IOException {
        return read(basePath(buildId));
    }

    public boolean baseExists(UUID buildId) {
        return Files.isRegularFile(basePath(buildId));
    }

    private Path basePath(UUID buildId) {
        return dir.resolve(buildId + ".base.nbt");
    }

    private Optional<CompoundTag> read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return Optional.empty();
        return Optional.of(upgrade.apply(NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap())));
    }

    public Optional<CompoundTag> load(UUID buildId) throws IOException {
        return load(buildId, false);
    }

    public Optional<CompoundTag> load(UUID buildId, boolean redo) throws IOException {
        return read(path(buildId, redo));
    }

    public boolean exists(UUID buildId) {
        return exists(buildId, false);
    }

    public boolean exists(UUID buildId, boolean redo) {
        return Files.isRegularFile(path(buildId, redo));
    }

    public void delete(UUID buildId) throws IOException {
        Files.deleteIfExists(path(buildId));
    }

    Path path(UUID buildId) {
        return path(buildId, false);
    }

    private Path path(UUID buildId, boolean redo) {
        return dir.resolve(buildId + (redo ? ".redo.nbt" : ".nbt"));
    }

    public boolean pending(UUID buildId) {
        return Files.exists(dir.resolve(buildId + ".pending"));
    }

    public void beginRestore(UUID buildId, boolean redo) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(buildId + ".pending"), redo ? "redo\n" : "undo\n",
            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    public void finishRestore(UUID buildId) throws IOException {
        Files.delete(dir.resolve(buildId + ".pending"));
    }
}
