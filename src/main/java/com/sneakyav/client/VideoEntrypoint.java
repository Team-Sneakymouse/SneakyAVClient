package com.sneakyav.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
import org.slf4j.LoggerFactory;

/**
 * The video module's entry point. The jar also runs on Minecraft 26.2 and 26.3, but video links against 26.4, so this
 * class and {@link VideoMixinPlugin} use nothing of it unless the game is 26.4: there the video module is off.
 */
public final class VideoEntrypoint implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        start(minecraftVersion());
    }

    static void start(String minecraft) {
        boolean on = supported(minecraft);
        LoggerFactory.getLogger("SneakyAV").info("SneakyAV video: {} on Minecraft {} (needs 26.4)", on ? "on" : "off", minecraft);
        if (on) new SneakyAVClient().onInitializeClient();
    }

    static boolean supported(String minecraft) {
        try {
            return VersionPredicate.parse("~26.4").test(Version.parse(minecraft));
        } catch (VersionParsingException e) {
            return false;
        }
    }

    static String minecraftVersion() {
        return FabricLoader.getInstance().getModContainer("minecraft")
                .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
    }
}
