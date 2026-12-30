package com.sneakyav.client.relief.sheet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Sodium Extra's switch for all moving textures. It asks it where Minecraft moves them on, and the items' go on elsewhere. */
final class SodiumExtra {
    private static final Logger LOG = LoggerFactory.getLogger("SneakyAV");
    private static Method options;
    private static Field settings, on;

    static {
        try {
            options = Class.forName("me.flashyreese.mods.sodiumextra.client.SodiumExtraClientMod").getMethod("options");
            settings = options.getReturnType().getField("animationSettings");
            on = settings.getType().getField("animation");
        } catch (ClassNotFoundException e) {
            options = null;
        } catch (ReflectiveOperationException | LinkageError e) {
            unknown(e);
        }
    }

    private SodiumExtra() {
    }

    private static void unknown(Throwable e) {
        options = null;
        LOG.warn("Item textures move whatever Sodium Extra is set to: this version of it isn't known", e);
    }

    /** False if the player wants all textures to stay as they are. */
    static boolean moving() {
        if (options == null) return true;
        try {
            return on.getBoolean(settings.get(options.invoke(null)));
        } catch (ReflectiveOperationException | RuntimeException e) {
            unknown(e);
            return true;
        }
    }
}
