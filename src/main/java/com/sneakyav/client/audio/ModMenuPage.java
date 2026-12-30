package com.sneakyav.client.audio;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

/** The menu as Mod Menu's settings page for this mod. Only Mod Menu loads this class. */
public final class ModMenuPage implements ModMenuApi {

    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return AudioScreen::new;
    }
}
