package com.multicore;

import com.mojang.logging.LogUtils;
import com.multicore.command.MultiCoreCommand;
import com.multicore.compat.DimThreadCompat;
import com.multicore.config.MultiCoreConfig;
import com.multicore.core.ContentPolicy;
import com.multicore.core.CrossDimension;
import com.multicore.core.CrossLevel;
import com.multicore.core.ListenerSerializer;
import com.multicore.core.ParallelTicker;
import com.multicore.core.ShutdownWatchdog;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;

@Mod(MultiCore.MOD_ID)
public final class MultiCore {
    public static final String MOD_ID = "multicore";
    public static final Logger LOGGER = LogUtils.getLogger();

    public MultiCore(IEventBus modBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.COMMON, MultiCoreConfig.SPEC);
        modBus.addListener(ModConfigEvent.Loading.class, e -> applyConfig());
        modBus.addListener(ModConfigEvent.Reloading.class, e -> applyConfig());

        NeoForge.EVENT_BUS.addListener(RegisterCommandsEvent.class, e -> MultiCoreCommand.register(e.getDispatcher()));
        // Wrap listeners once every mod has registered, and again after startup to catch late registrations.
        NeoForge.EVENT_BUS.addListener(ServerAboutToStartEvent.class, e -> ListenerSerializer.wrapAll(NeoForge.EVENT_BUS));
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, e -> {
            ListenerSerializer.wrapAll(NeoForge.EVENT_BUS);
            // Logs whether dimthread or MultiCore ticks the dimensions (dimthread's hook may run before MultiCore's).
            DimThreadCompat.isTicking(e.getServer());
            com.multicore.map.ThreadMap.onServerStarted(e.getServer());
            LOGGER.info("[MultiCore] Static guard: {} shared static collections and {} per-world state classes listed; {} mod methods "
                    + "take the lock so far (more as classes load)", com.multicore.compat.StaticGuard.fieldCount(),
                    com.multicore.compat.StaticGuard.perWorldCount(), com.multicore.compat.StaticGuard.wrapped());
        });
        NeoForge.EVENT_BUS.addListener(ServerStoppingEvent.class, e -> {
            com.multicore.map.ThreadMap.onServerStopping(e.getServer());
            ShutdownWatchdog.onStopping(e.getServer());
        });
        NeoForge.EVENT_BUS.addListener(ServerStoppedEvent.class, e -> {
            ShutdownWatchdog.onStopped();
            ParallelTicker.get().retireAll();
        });
        // Mods can register listeners at any time (on reload, when a feature switches on); pick those up every 30 s.
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, e -> {
            com.multicore.map.ThreadMap.onTick(e.getServer());
            if (e.getServer().getTickCount() % 600 == 0) {
                ListenerSerializer.wrapAll(NeoForge.EVENT_BUS);
                if (DimThreadCompat.isTicking(e.getServer())) {
                    ParallelTicker.get().retireAll();
                }
            }
        });
    }

    private static void applyConfig() {
        ParallelTicker.get().configure(
                MultiCoreConfig.ENABLED.get(),
                MultiCoreConfig.SERIAL_DIMENSIONS.get(),
                MultiCoreConfig.FALLBACK_TO_SERIAL_ON_ERROR.get(),
                MultiCoreConfig.SLOW_PHASE_WARN_MS.get());
        // The GameTest server keeps one dimension per thread: its tests check that dimensions tick in parallel.
        // ThreadGroupTests groups them itself.
        boolean gameTests = System.getProperty("neoforge.enabledGameTestNamespaces") != null;
        ParallelTicker.get().configureGroups(new com.multicore.core.ThreadGroups.Settings(MultiCoreConfig.MAX_THREADS.get(),
                gameTests ? 1 : MultiCoreConfig.MAX_DIMENSIONS_PER_THREAD.get(), MultiCoreConfig.THREAD_TARGET_MS.get()),
                gameTests ? java.util.List.of() : MultiCoreConfig.THREAD_GROUPS.get());
        ContentPolicy.configure(MultiCoreConfig.SERIALIZE_UNSAFE_MODS.get(), MultiCoreConfig.THREAD_SAFE_MODS.get(),
                MultiCoreConfig.THREAD_SAFE_LISTENERS.get());
        ContentPolicy.configureContent(MultiCoreConfig.THREAD_SAFE_CONTENT.get(), MultiCoreConfig.LOCKED_CONTENT.get(),
                MultiCoreConfig.UNLOCK_ALL_MODS.get(), MultiCoreConfig.LOCKED_LISTENERS.get());
        ContentPolicy.configureRegions(MultiCoreConfig.REGION_SAFE_MODS.get(), MultiCoreConfig.REGION_SAFE_LISTENERS.get(),
                MultiCoreConfig.REGION_SAFE_CONTENT.get());
        com.multicore.core.RegionTicker.configure(MultiCoreConfig.REGIONS_ENABLED.get(), MultiCoreConfig.REGION_SIZE_CHUNKS.get(),
                MultiCoreConfig.REGION_THREADS.get(), MultiCoreConfig.REGION_MIN_ENTITIES.get(),
                MultiCoreConfig.REGION_MIN_BLOCK_ENTITIES.get(), MultiCoreConfig.REGION_EXCLUDED_DIMENSIONS.get());
        int maxShift = Math.max(1, 31 - Integer.numberOfLeadingZeros(Math.max(2, MultiCoreConfig.REGION_SIZE_CHUNKS.get())));
        int minShift = Math.min(maxShift, Math.max(1, 31 - Integer.numberOfLeadingZeros(Math.max(2, MultiCoreConfig.REGION_MIN_SIZE_CHUNKS.get()))));
        com.multicore.core.RegionScaler.get().configure(new com.multicore.core.RegionScaler.Settings(
                // GameTests check splits on small worlds (always threadsPerDimension there); RegionTests turn it on for its own test.
                MultiCoreConfig.REGION_AUTO_SCALE.get() && System.getProperty("neoforge.enabledGameTestNamespaces") == null,
                MultiCoreConfig.REGION_TARGET_MS.get(), MultiCoreConfig.REGION_RELAX_MS.get(),
                2, MultiCoreConfig.REGION_THREADS.get(), minShift, maxShift, 100));
        // GameTests check that splits happen on small test worlds, where one thread is often faster.
        com.multicore.core.RegionGovernor.setEnabled(MultiCoreConfig.REGION_ONLY_WHEN_FASTER.get()
                && System.getProperty("neoforge.enabledGameTestNamespaces") == null);
        // GameTest worlds have no players and run slow: every far belt would be slowed and break the Create tests.
        com.multicore.core.LagShield.configure(MultiCoreConfig.LAG_SHIELD.get() && System.getProperty("neoforge.enabledGameTestNamespaces") == null, MultiCoreConfig.LAG_SHIELD_TARGET_MS.get(),
                MultiCoreConfig.LAG_SHIELD_MAX_SKIP.get(), MultiCoreConfig.LAG_SHIELD_NEAR_RADIUS.get(), MultiCoreConfig.LAG_SHIELD_THROTTLED.get());
        CrossDimension.setDeferWrites(MultiCoreConfig.DEFER_CROSS_DIMENSION_WRITES.get());
        CrossLevel.setLogging(MultiCoreConfig.LOG_CROSS_DIMENSION_ACCESS.get());
        // The GameTest server keeps auto-adjust off: its tests check where each dimension ticks. Its own tests turn it on.
        boolean gameTestServer = System.getProperty("neoforge.enabledGameTestNamespaces") != null;
        long retry = MultiCoreConfig.AUTO_RETRY_MINUTES.get() * 1200L;
        com.multicore.core.AutoAdjust.get().configure(new com.multicore.core.AutoAdjust.Settings(
                MultiCoreConfig.AUTO_ADJUST.get() && !gameTestServer,
                MultiCoreConfig.AUTO_IDLE_MS.get(), MultiCoreConfig.AUTO_BUSY_MS.get(), MultiCoreConfig.AUTO_LOAD_MS.get(),
                MultiCoreConfig.AUTO_MIN_SPEEDUP.get(), 100, MultiCoreConfig.AUTO_LOAD_SECONDS.get() * 20, retry, Math.max(retry, 20L * 60 * 60)));
    }
}
