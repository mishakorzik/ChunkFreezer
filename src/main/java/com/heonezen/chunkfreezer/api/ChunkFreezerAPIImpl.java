package com.heonezen.chunkfreezer.api;

import com.heonezen.chunkfreezer.config.Settings;
import com.heonezen.chunkfreezer.freeze.FrozenChunkManager;
import com.heonezen.chunkfreezer.listener.BarrierListener;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.List;

/** Internal implementation of {@link ChunkFreezerAPI}. Other plugins should only ever reference
 *  the interface, obtained via {@link ChunkFreezerAPI#get()} or the ServicesManager.
 *
 *  <p>One instance lives for the plugin's entire lifetime and is registered with the
 *  ServicesManager exactly once - {@code /chunk reload} swaps what it delegates to (see
 *  {@link #update}) instead of replacing the registered instance. A plugin that looked the API up
 *  once in its own {@code onEnable()} and kept the reference therefore keeps seeing live data
 *  across a ChunkFreezer reload. All methods are safe to call from any thread. */
public final class ChunkFreezerAPIImpl implements ChunkFreezerAPI {

    /** Square radius cap for isNearFrozenChunk(), so a badly-behaved caller can't ask for an
     *  unbounded area. */
    private static final int MAX_RADIUS = 64;

    /** Everything the API reads, swapped atomically as one unit on reload/disable. */
    private record State(FrozenChunkManager manager, Settings settings, BarrierListener barrier) {}

    private volatile State state = new State(null, null, null);

    /** Called on enable, after every /chunk reload, and with nulls on disable. */
    public void update(FrozenChunkManager manager, Settings settings, BarrierListener barrierListener) {
        this.state = new State(manager, settings, barrierListener);
    }

    @Override
    public boolean isChunkFrozen(World world, int chunkX, int chunkZ) {
        FrozenChunkManager m = state.manager();
        return m != null && m.isFrozen(world, chunkX, chunkZ);
    }

    @Override
    public boolean isNearFrozenChunk(World world, int chunkX, int chunkZ, int radiusInChunks) {
        FrozenChunkManager m = state.manager();
        return m != null && m.isNearFrozen(world, chunkX, chunkZ, Math.max(0, Math.min(MAX_RADIUS, radiusInChunks)));
    }

    @Override
    public boolean isPlayerInFrozenChunk(Player player) {
        if (player == null || !player.isOnline()) return false;
        BarrierListener bl = state.barrier();
        return bl != null && bl.isPlayerInFrozenChunk(player.getUniqueId());
    }

    @Override
    public FrozenChunkManager.FreezeCause getFreezeCause(World world, int chunkX, int chunkZ) {
        FrozenChunkManager m = state.manager();
        return m == null ? null : m.getFreezeCause(world, chunkX, chunkZ);
    }

    @Override
    public Collection<FrozenChunkManager.FrozenInfo> getFrozenChunks() {
        FrozenChunkManager m = state.manager();
        return m == null ? List.of() : m.getFrozenChunks();
    }

    @Override
    public boolean isBarrierEnabled() {
        Settings s = state.settings();
        return s != null && s.barrierEnabled;
    }
}
