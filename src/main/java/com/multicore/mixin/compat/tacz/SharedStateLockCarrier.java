package com.multicore.mixin.compat.tacz;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/**
 * Empty on purpose. TaCZ (guns) keeps one SyncedEntityData for the whole server: every change to a shooter's data (ammo
 * check, reload state, bolt, aiming...) is added to one plain ArrayList of dirty entities, and the main thread sends them
 * to the clients at the end of the tick. Its holder lookups fill plain HashMaps too. With players and mobs ticking on
 * several dimension and region threads at once, two adds at the same time lose one, and that change never reaches the
 * client: guns' ammo did not update (reported 2026-11-30). {@code MultiCoreMixinPlugin.postApply} makes every method of
 * it take the mod lock.
 */
@Pseudo
@Mixin(targets = "com.tacz.guns.entity.sync.core.SyncedEntityData", remap = false)
public abstract class SharedStateLockCarrier {
}
