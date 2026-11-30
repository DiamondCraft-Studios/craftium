package dev.craftium.client.mixin.fabric;

import com.mojang.blaze3d.platform.InputConstants;
import dev.craftium.client.CraftiumClient;
import java.util.Map;
import net.minecraft.client.KeyMapping;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Minecraft 1.21.1 on Fabric gives each key to one mapping only: the last one put in the lookup takes the key's presses
 * away from every other mapping on it. Craftium reads its editor and builder keys itself, so it takes them out of that
 * lookup and gives their keys back to the game's and other mods' mappings. NeoForge looks up every mapping on a key, so
 * it needs none of this.
 */
@Mixin(KeyMapping.class)
abstract class KeyLookupMixin {
    @Shadow
    @Final
    private static Map<String, KeyMapping> ALL;

    @Shadow
    @Final
    private static Map<InputConstants.Key, KeyMapping> MAP;

    @Inject(method = "resetMapping", at = @At("TAIL"))
    private static void craftium$giveKeysBack(CallbackInfo ci) {
        if (!MAP.values().removeIf(CraftiumClient::readDirectly)) return;
        for (KeyMapping mapping : ALL.values())
            if (!CraftiumClient.readDirectly(mapping))
                MAP.putIfAbsent(InputConstants.getKey(mapping.saveString()), mapping);
    }
}
