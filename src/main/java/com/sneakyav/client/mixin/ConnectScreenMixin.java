package com.sneakyav.client.mixin;

import com.sneakyav.client.ServerIdentity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.TransferState;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The address a connection is made to. When a server sends the player on to another one, the game still names the first
 * (its ServerData is kept), but the new connection starts here too, with the new address.
 */
@Mixin(ConnectScreen.class)
public abstract class ConnectScreenMixin {
    @Inject(method = "startConnecting", at = @At("HEAD"))
    private static void sneakyav$connecting(Screen parent, Minecraft minecraft, ServerAddress address, ServerData data, boolean quickPlay,
                                            TransferState transfer, CallbackInfo ci) {
        ServerIdentity.connecting(address.getHost(), address.getPort());
    }
}
