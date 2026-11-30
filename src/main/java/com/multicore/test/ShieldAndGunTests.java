package com.multicore.test;

import com.multicore.MultiCore;
import com.multicore.core.LagShield;
import com.multicore.core.Stats;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.EntityTickEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/** The lag shield (2026-11-30) and TaCZ's shared synced-data list (guns' ammo not updating, 2026-11-30). */
@GameTestHolder(MultiCore.MOD_ID)
@PrefixGameTestTemplate(false)
public final class ShieldAndGunTests {
    private ShieldAndGunTests() {
    }

    /**
     * With a target no server can meet (1 microsecond), furnaces on the throttle list are slowed after a few seconds:
     * far ones skip ticks, one next to a player never does. Then the shield is turned off again and nothing is slowed.
     */
    @GameTest(template = "empty", batch = "lag_shield", timeoutTicks = 600)
    public static void lagShieldSlowsOnlyFarListedBlockEntities(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos o = helper.absolutePos(BlockPos.ZERO);
        BlockPos near = new BlockPos(o.getX() + 7000, 120, o.getZ() + 7000);
        BlockPos far = near.offset(200, 0, 0);
        ServerPlayer player = PlayerTests.join(level, "mcrtshield", near.offset(2, -1, 0));
        level.setChunkForced(far.getX() >> 4, far.getZ() >> 4, true);
        level.setBlock(near, Blocks.FURNACE.defaultBlockState(), 3);
        level.setBlock(far, Blocks.FURNACE.defaultBlockState(), 3);
        LagShield.configure(true, 0.001, 4, 16, List.of("minecraft:furnace"));
        long skipsBefore = Stats.LAG_SHIELD_SKIPS.sum();
        BlockEntityType<?> furnace = BlockEntityType.FURNACE;
        AtomicInteger nearSkipped = new AtomicInteger(), farSkipped = new AtomicInteger(), checks = new AtomicInteger();
        helper.onEachTick(() -> {
            if (LagShield.slowdown(level) <= 1) return;
            checks.incrementAndGet();
            if (LagShield.skip(level, near, furnace)) nearSkipped.incrementAndGet();
            if (LagShield.skip(level, far, furnace)) farSkipped.incrementAndGet();
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(LagShield.slowdown(level) >= 3, "the shield did not slow the world (1/" + LagShield.slowdown(level) + ")");
            helper.assertTrue(checks.get() >= 20, "only " + checks.get() + " slowed ticks so far");
            helper.assertTrue(nearSkipped.get() == 0, "a furnace next to the player skipped " + nearSkipped.get() + " ticks");
            helper.assertTrue(farSkipped.get() > checks.get() / 3, "the far furnace skipped only " + farSkipped.get() + " of " + checks.get());
            helper.assertTrue(!LagShield.skip(level, far, BlockEntityType.CHEST), "a type not on the list was slowed");
            helper.assertTrue(Stats.LAG_SHIELD_SKIPS.sum() > skipsBefore, "no real block entity tick was skipped");
            LagShield.configure(false, 45, 4, 48, List.of());
            helper.assertTrue(!LagShield.skip(level, far, furnace), "still slowed after turning the shield off");
            level.setChunkForced(far.getX() >> 4, far.getZ() >> 4, false);
            PlayerTests.leave(player);
        });
    }

    /**
     * TaCZ: pigs in three dimensions, each ticking on its own thread, change their shooter data many times per tick. Every
     * change adds the pig to TaCZ's one list of entities to send; before the flush at the end of the tick that list must
     * hold every add (adds lost to a race never reach the client: ammo not updating). Passes at once without TaCZ.
     */
    @GameTest(template = "empty", batch = "tacz_sync", timeoutTicks = 400)
    public static void gunDataChangesFromEveryWorldThreadReachTheSyncList(GameTestHelper helper) throws Exception {
        if (!ModList.get().isLoaded("tacz")) {
            helper.succeed();
            return;
        }
        Class<?> dataClass = Class.forName("com.tacz.guns.entity.sync.core.SyncedEntityData");
        Object instance = dataClass.getMethod("instance").invoke(null);
        Method set = null;
        for (Method m : dataClass.getMethods()) if (m.getName().equals("set") && m.getParameterCount() == 3) set = m;
        Method dirty = dataClass.getMethod("getDirtyEntities");
        Object key = Class.forName("com.tacz.guns.entity.sync.ModSyncedEntityData").getField("SHOOT_COOL_DOWN_KEY").get(null);
        Method setter = set;
        var server = helper.getLevel().getServer();
        List<Pig> pigs = new ArrayList<>();
        List<ResourceKey<Level>> dims = List.of(Level.OVERWORLD, Level.NETHER, Level.END);
        for (int d = 0; d < dims.size(); d++) {
            ServerLevel level = server.getLevel(dims.get(d));
            BlockPos at = d == 0 ? helper.absolutePos(BlockPos.ZERO).offset(7300, 120 - helper.absolutePos(BlockPos.ZERO).getY(), 7300) : new BlockPos(5300 + d * 100, 120, 5300);
            level.setChunkForced(at.getX() >> 4, at.getZ() >> 4, true);
            level.getChunk(at.getX() >> 4, at.getZ() >> 4);
            for (int i = 0; i < 15; i++) {
                Pig pig = EntityType.PIG.create(level);
                pig.setNoAi(true);
                pig.setNoGravity(true);
                pig.setInvulnerable(true);
                pig.moveTo(at.getX() + (i % 4), at.getY(), at.getZ() + i / 4, 0, 0);
                level.addFreshEntity(pig);
                pigs.add(pig);
            }
        }
        AtomicInteger adds = new AtomicInteger(), lost = new AtomicInteger(), ticks = new AtomicInteger();
        AtomicReference<Throwable> error = new AtomicReference<>();
        java.util.Set<Pig> mine = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
        mine.addAll(pigs);
        Object tickListener = new Object() {
            long value;

            @net.neoforged.bus.api.SubscribeEvent
            public void tick(EntityTickEvent.Pre e) {
                if (!(e.getEntity() instanceof Pig pig) || !mine.contains(pig)) return;
                try {
                    for (int i = 0; i < 20; i++) {
                        setter.invoke(instance, pig, key, ++this.value * 1000 + pig.getId());
                        adds.incrementAndGet();
                    }
                } catch (Throwable t) {
                    error.compareAndSet(null, t);
                }
            }

            // Before TaCZ's own flush (normal priority) empties the list.
            @net.neoforged.bus.api.SubscribeEvent(priority = EventPriority.HIGHEST)
            public void count(ServerTickEvent.Post e) {
                try {
                    int size = ((List<?>) dirty.invoke(instance)).size();
                    int expected = adds.getAndSet(0);
                    if (expected > 0) {
                        ticks.incrementAndGet();
                        if (size < expected) lost.addAndGet(expected - size);
                    }
                } catch (Throwable t) {
                    error.compareAndSet(null, t);
                }
            }
        };
        NeoForge.EVENT_BUS.register(tickListener);
        helper.succeedWhen(() -> {
            helper.assertTrue(error.get() == null, "TaCZ's sync data broke: " + error.get());
            helper.assertTrue(lost.get() == 0, lost.get() + " changes were lost from TaCZ's sync list");
            helper.assertTrue(ticks.get() >= 100, "only " + ticks.get() + " ticks checked");
            NeoForge.EVENT_BUS.unregister(tickListener);
            pigs.forEach(net.minecraft.world.entity.Entity::discard);
        });
    }
}
