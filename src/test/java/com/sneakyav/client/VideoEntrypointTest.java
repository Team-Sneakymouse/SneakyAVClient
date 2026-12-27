package com.sneakyav.client;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertThrows;

/** Runs the entry point under a class loader that has neither Minecraft nor the rest of the video module. */
class VideoEntrypointTest {
    private static final String ENTRY = "com.sneakyav.client.VideoEntrypoint";

    private static final class NoVideo extends ClassLoader {
        NoVideo() {
            super(VideoEntrypointTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("net.minecraft.") || name.startsWith("com.mojang.") || name.startsWith("com.sneakyav.protocol.")
                    || name.startsWith("com.sneakyav.client.") && !name.equals(ENTRY)) throw new ClassNotFoundException(name);
            if (!name.equals(ENTRY)) return super.loadClass(name, resolve);
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) return loaded;
            try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                byte[] b = in.readAllBytes();
                return defineClass(name, b, 0, b.length);
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
    }

    private static void start(String minecraft) throws Throwable {
        var method = new NoVideo().loadClass(ENTRY).getDeclaredMethod("start", String.class);
        method.setAccessible(true);
        try {
            method.invoke(null, minecraft);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    void onOlderVersionsNothingOfTheVideoModuleLoads() throws Throwable {
        start("26.2");
        start("26.3");
        start("26.3.1");
        // the control: on 26.4 it does reach for the module
        assertThrows(NoClassDefFoundError.class, () -> start("26.4"));
        assertThrows(NoClassDefFoundError.class, () -> start("26.4.1"));
    }
}
