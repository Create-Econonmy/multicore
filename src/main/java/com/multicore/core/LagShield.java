package com.multicore.core;

import com.multicore.MultiCore;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntityType;

/**
 * Keeps a world that is still too slow (one big factory that more threads cannot split) feeling normal to its players.
 * <p>
 * When a world's tick stays over the target, the block entities on the throttle list (belts, chutes, funnels, tunnels,
 * Tom's Simple Storage cables and connectors...) that are farther than {@code nearRadius} from every player in that world
 * tick only every 2nd, 3rd... tick instead of every tick, staggered so they do not all run on the same tick. Everything a
 * player can see up close (machines next to them, mobs, the players themselves: moving, eating, mining) ticks every tick
 * as before. Far away, items just travel slower while the world is overloaded; nothing is lost or duplicated, since a
 * skipped block entity simply does not run that tick. The slowdown goes back down step by step once the world is fast
 * again.
 * <p>
 * Everything here is read by tick threads and written by the main thread between ticks.
 */
public final class LagShield {
    /** How long the world must stay over (or under) the target before the slowdown changes by one step. */
    private static final int STEP_TICKS = 40;

    private static volatile boolean enabled = true;
    private static volatile double targetMs = 45;
    private static volatile int maxSkip = 4;
    private static volatile int nearRadius = 48;
    private static volatile List<Pattern> patterns = List.of();
    private static final Map<BlockEntityType<?>, Boolean> MATCHES = new ConcurrentHashMap<>();
    private static final Map<Level, State> STATES = new ConcurrentHashMap<>();

    private LagShield() {
    }

    private static final class State {
        double avgMs = Double.NaN;
        int over, under;
        /** 1 = off; N = throttled block entities far from players tick once every N ticks. */
        volatile int every = 1;
        /** Players' block X and Z, two ints each; replaced (never changed) between ticks. */
        volatile int[] players = new int[0];
    }

    public static void configure(boolean on, double target, int max, int radius, Collection<? extends String> globs) {
        enabled = on;
        targetMs = Math.max(0.001, target);
        maxSkip = Math.max(1, max);
        nearRadius = Math.max(0, radius);
        List<Pattern> list = new ArrayList<>();
        for (String g : globs) {
            list.add(Pattern.compile(Pattern.quote(g.trim()).replace("*", "\\E.*\\Q")));
        }
        patterns = List.copyOf(list);
        MATCHES.clear();
        if (!on) {
            STATES.values().forEach(s -> s.every = 1);
        }
    }

    public static boolean enabled() {
        return enabled;
    }

    /** 1 when the world ticks everything every tick, else the N of "once every N ticks". */
    public static int slowdown(Level level) {
        State s = STATES.get(level);
        return s == null ? 1 : s.every;
    }

    public static int nearRadius() {
        return nearRadius;
    }

    public static double targetMs() {
        return targetMs;
    }

    /**
     * Tick thread, before a block entity ticks: true to skip it this tick. Cheap when the world is fast (one map lookup).
     */
    public static boolean skip(Level level, BlockPos pos, BlockEntityType<?> type) {
        if (!enabled) return false;
        State s = STATES.get(level);
        if (s == null) return false;
        int every = s.every;
        if (every <= 1) return false;
        if (!MATCHES.computeIfAbsent(type, LagShield::matches)) return false;
        int x = pos.getX(), z = pos.getZ();
        int[] players = s.players;
        long r2 = (long) nearRadius * nearRadius;
        for (int i = 0; i + 1 < players.length; i += 2) {
            long dx = x - players[i], dz = z - players[i + 1];
            if (dx * dx + dz * dz <= r2) return false;
        }
        // Staggered: each block entity has its own turn, so the work is spread over the N ticks.
        long turn = level.getGameTime() + (BlockPos.asLong(x >> 2, 0, z >> 2) * 0x9E3779B97F4A7C15L >>> 40);
        if (Math.floorMod(turn, every) == 0) return false;
        Stats.LAG_SHIELD_SKIPS.increment();
        return true;
    }

    private static boolean matches(BlockEntityType<?> type) {
        ResourceLocation id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type);
        if (id == null) return false;
        String name = id.toString();
        for (Pattern p : patterns) {
            if (p.matcher(name).matches()) return true;
        }
        return false;
    }

    /** Main thread, between ticks: each world's tick time and where its players are. */
    public static void endTick(MinecraftServer server, Map<? extends Object, Long> levelNanos) {
        if (!enabled) return;
        double serverMs = server.getAverageTickTimeNanos() / 1e6;
        for (ServerLevel level : server.getAllLevels()) {
            State s = STATES.computeIfAbsent(level, l -> new State());
            Long nanos = levelNanos.get(level.dimension());
            // A world ticked on the main thread has no time of its own: the server's tick time stands for it.
            double ms = nanos != null ? nanos / 1e6 : serverMs;
            s.avgMs = Double.isNaN(s.avgMs) ? ms : s.avgMs * 0.9 + ms * 0.1;
            List<ServerPlayer> list = level.players();
            int[] pos = new int[list.size() * 2];
            for (int i = 0; i < list.size(); i++) {
                BlockPos p = list.get(i).blockPosition();
                pos[i * 2] = p.getX();
                pos[i * 2 + 1] = p.getZ();
            }
            s.players = pos;
            int before = s.every;
            if (s.avgMs > targetMs) {
                s.under = 0;
                if (++s.over >= STEP_TICKS && s.every < maxSkip) {
                    s.every++;
                    s.over = 0;
                }
            } else if (s.avgMs < targetMs * 0.6) {
                s.over = 0;
                if (++s.under >= STEP_TICKS && s.every > 1) {
                    s.every--;
                    s.under = 0;
                }
            } else {
                s.over = 0;
                s.under = 0;
            }
            if (s.every != before) {
                MultiCore.LOGGER.info("[MultiCore] lag shield: {} at {} ms/tick, far belts/chutes/funnels now tick {}",
                        level.dimension().location(), String.format(java.util.Locale.ROOT, "%.1f", s.avgMs),
                        s.every == 1 ? "every tick again" : "once every " + s.every + " ticks");
            }
        }
        STATES.keySet().removeIf(l -> server.getLevel(l.dimension()) != l);
    }
}
