package com.tiers.mixin.client;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.tiers.TiersClient;
import com.tiers.profile.PlayerProfile;
import com.tiers.profile.Status;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(net.minecraft.client.renderer.entity.LivingEntityRenderer.class)
public abstract class ShowOwnNametagClientMixin {
    @ModifyReturnValue(at = @At("RETURN"), method = "shouldShowName")
    private boolean tiers$showOwnNametag(boolean original, LivingEntity entity, double distanceToCameraSq) {
        if (original || !TiersClient.toggleMod || !(entity instanceof Player))
            return original;

        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player != entity || minecraft.options.getCameraType().isFirstPerson())
            return original;

        // Keep vanilla's normal nameplate distance and invisibility restrictions.
        if (distanceToCameraSq > 4096.0 || entity.isInvisibleTo(minecraft.player))
            return original;

        PlayerProfile profile = TiersClient.readyPlayerProfiles.get(entity.getScoreboardName());
        if (profile == null || profile.status != Status.READY)
            return original;

        return !profile.toAppendLeft.getString().isBlank()
                || !profile.toAppendRight.getString().isBlank();
    }
}
