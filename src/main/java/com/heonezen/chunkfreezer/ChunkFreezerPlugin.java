package com.heonezen.chunkfreezer;

import com.heonezen.chunkfreezer.api.ChunkFreezerAPI;
import com.heonezen.chunkfreezer.api.ChunkFreezerAPIImpl;
import com.heonezen.chunkfreezer.command.ChunkCommand;
import com.heonezen.chunkfreezer.config.Lang;
import com.heonezen.chunkfreezer.config.Settings;
import com.heonezen.chunkfreezer.freeze.FrozenChunkManager;
import com.heonezen.chunkfreezer.listener.BarrierListener;
import com.heonezen.chunkfreezer.listener.ProtectionListener;
import com.heonezen.chunkfreezer.listener.RegionBorderListener;
import com.heonezen.chunkfreezer.monitor.ChunkMonitor;
import com.heonezen.chunkfreezer.redstone.RedstoneLoopProtector;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;

public final class ChunkFreezerPlugin extends JavaPlugin {

    /** Created once and kept across /chunk reload, so chunks that are frozen right now stay
     *  frozen through a reload instead of every crash machine being released at once. */
    private FrozenChunkManager manager;
    private ChunkMonitor chunkMonitor;
    private BarrierListener barrierListener;
    private RegionBorderListener regionBorderListener;
    private final ChunkCommand chunkCommand = new ChunkCommand(this);
    /** Registered with the ServicesManager once; a reload swaps what it delegates to, so other
     *  plugins holding on to the instance keep seeing live data. */
    private final ChunkFreezerAPIImpl apiImpl = new ChunkFreezerAPIImpl();

    @Override
    public synchronized void onEnable() {
        saveDefaultConfig();
        initComponents();
        // Only now that everything is wired up can a command or an API call reach the plugin.
        PluginCommand cmd = getCommand("chunk");
        if (cmd != null) {
            cmd.setExecutor(chunkCommand);
            cmd.setTabCompleter(chunkCommand);
        }
        Bukkit.getServicesManager().register(ChunkFreezerAPI.class, apiImpl, this, ServicePriority.Normal);
    }

    private void initComponents() {
        Settings settings = new Settings(getConfig(), getLogger());
        Lang lang = loadLang();
        if (manager == null) manager = new FrozenChunkManager(getLogger(), settings);
        else manager.updateSettings(settings);
        // A protection that was switched off by the reload would never release its chunks again.
        if (!settings.entitiesProtectionEnabled) manager.releaseCause(FrozenChunkManager.FreezeCause.ENTITY);
        if (!settings.redstoneProtectionEnabled) {
            manager.releaseCause(FrozenChunkManager.FreezeCause.REDSTONE);
            manager.clearRedstoneMutes();
        }

        PluginManager pm = Bukkit.getPluginManager();
        pm.registerEvents(new ProtectionListener(this, settings, manager, lang), this);

        barrierListener = new BarrierListener(this, settings, manager, lang);
        pm.registerEvents(barrierListener, this);
        manager.setFrozenSetListener(barrierListener::syncLivingMoveListener);
        barrierListener.syncLivingMoveListener();
        barrierListener.startParticleTasks();

        if (settings.redstoneProtectionEnabled) pm.registerEvents(new RedstoneLoopProtector(this, settings, manager, lang), this);

        regionBorderListener = new RegionBorderListener(this, settings);
        pm.registerEvents(regionBorderListener, this);
        regionBorderListener.startTasks();

        // Always created: /chunk despawn works whether or not automatic monitoring is enabled;
        // entities-protection.enabled still controls the automatic freezing inside it.
        chunkMonitor = new ChunkMonitor(this, settings, manager, lang);
        pm.registerEvents(chunkMonitor, this);
        chunkMonitor.runStartupScan();

        chunkCommand.update(manager, lang, chunkMonitor, barrierListener);
        apiImpl.update(manager, settings, barrierListener);
    }

    /** Loads language.yml fresh from disk (writing the bundled default first if it's missing). */
    private Lang loadLang() {
        File langFile = new File(getDataFolder(), "language.yml");
        if (!langFile.exists()) saveResource("language.yml", false);
        return new Lang(YamlConfiguration.loadConfiguration(langFile));
    }

    private void teardownComponents() {
        if (manager != null) manager.setFrozenSetListener(null);
        if (chunkMonitor != null) { chunkMonitor.shutdown(); chunkMonitor = null; }
        if (barrierListener != null) { barrierListener.shutdown(); barrierListener = null; }
        if (regionBorderListener != null) { regionBorderListener.shutdown(); regionBorderListener = null; }
    }

    /** /chunk reload. Synchronized: two admins reloading at the same moment (on Folia from two
     *  different region threads) must not interleave teardown and init. */
    public synchronized void reloadPlugin() {
        teardownComponents();
        HandlerList.unregisterAll(this);
        reloadConfig();
        initComponents();
    }

    @Override
    public synchronized void onDisable() {
        Bukkit.getServicesManager().unregisterAll(this);
        apiImpl.update(null, null, null);
        teardownComponents();
        if (manager != null) {
            manager.shutdown();
            manager = null;
        }
    }
}
