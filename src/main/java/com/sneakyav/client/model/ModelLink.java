package com.sneakyav.client.model;

import com.mojang.blaze3d.vertex.PoseStack;
import com.sneakyav.protocol.ModelFile;
import com.sneakyav.protocol.ModelMessage;
import com.sneakyav.protocol.Playing;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Creatures the mod draws and moves itself. The server offers a model by its hash when one is near; this fetches it once,
 * with its pictures, says it has it, and from then on gets only what the creature does, not where each of its parts is.
 * Until then, and without the mod, the server sends the parts as always.
 *
 * <p>All on the client thread.
 */
public final class ModelLink {
    private static final Logger LOG = LoggerFactory.getLogger("SneakyAV");
    /** Of all creatures together; a hundred of LoM's have a fiftieth of it. */
    private static final int MAX_FACES_SHOWN = 2_000_000, MAX_BONES_SHOWN = 100_000, MAX_SHOWN = 1024;
    /** In nanoseconds. */
    private static final long TICK = 50_000_000;

    private final ModelLibrary library;
    private final Consumer<ModelMessage> send;
    private final Set<String> allowedHosts;
    private final Map<Integer, Creature> shown = new HashMap<>();
    private long ticks;
    /** The server has it on; the player has it on. */
    private boolean enabled, wanted = true;

    public ModelLink(Path folder, Set<String> allowedHosts, Consumer<ModelMessage> send) {
        library = new ModelLibrary(folder, send);
        this.allowedHosts = allowedHosts;
        this.send = send;
    }

    /** WELCOME turned it on, or the server is gone or doesn't have it. */
    public void setEnabled(boolean on) {
        if (enabled && !on) forget();
        if (!enabled && on && !wanted) send.accept(new ModelMessage.Active(false));
        enabled = on;
    }

    /** The player's switch. Off: the server goes back to sending parts. */
    public void setWanted(boolean on) {
        if (wanted == on) return;
        wanted = on;
        if (!enabled) return;
        send.accept(new ModelMessage.Active(on));
        if (!on) forget();
    }

    private void forget() {
        shown.clear();
        library.clear();
    }

    /**
     * The game's own ticks are the time here: entities move by them, and take up what the server says at the next one. So
     * the creatures keep step with their riders, names and held items.
     */
    public void tick() {
        ticks++;
        shown.values().forEach(creature -> creature.advance(ticks * TICK)); // also while nothing is drawn
        if (!enabled) return;
        Set<ModelFile> used = Collections.newSetFromMap(new IdentityHashMap<>());
        shown.values().forEach(creature -> creature.files(used));
        library.tick(used);
    }

    private long nextTick() {
        return (ticks + 1) * TICK;
    }

    public void received(ModelMessage message) {
        if (!enabled || !wanted) return;
        switch (message) {
            case ModelMessage.Source m -> {
                ModelSource source = m.url().isEmpty() ? null : ModelSource.of(m.url(), allowedHosts);
                if (source == null && !m.url().isEmpty()) LOG.warn("SneakyAV: models aren't downloaded from where this server says, but through the game connection");
                library.source(source);
            }
            case ModelMessage.Offer m -> library.offered(m.hash());
            case ModelMessage.File m -> library.arrived(m.hash(), m.bytes());
            case ModelMessage.Show m -> {
                shown.remove(m.id());
                orCant(m.id(), () -> {
                    ModelFile file = library.ready(m.hash());
                    if (file == null || shown.size() >= MAX_SHOWN) throw new IOException("can't show it");
                    Creature creature = new Creature(file, m.angles().radians(), nextTick());
                    creature.look(look(m.look(), file, null));
                    creature.state(playable(m.playing(), file));
                    shown.put(m.id(), creature);
                });
            }
            case ModelMessage.State m -> {
                Creature creature = shown.get(m.id());
                if (creature != null) orCant(m.id(), () -> creature.state(playable(m.playing(), creature.file), nextTick()));
            }
            case ModelMessage.Turn m -> {
                Creature creature = shown.get(m.id());
                if (creature != null) creature.turn(m.angles().radians(), nextTick());
            }
            case ModelMessage.Look m -> {
                Creature creature = shown.get(m.id());
                if (creature != null) orCant(m.id(), () -> creature.look(look(m.look(), creature.file, creature)));
            }
            case ModelMessage.Hide m -> shown.remove(m.id());
            default -> { }
        }
    }

    private interface Try {
        void run() throws IOException;
    }

    /** One that can't be drawn must go back to the server, or nobody would show it. */
    private void orCant(int id, Try what) {
        try {
            what.run();
        } catch (IOException e) {
            LOG.debug("SneakyAV: can't draw a creature: {}", e.toString());
            shown.remove(id);
            send.accept(new ModelMessage.Cant(id));
        }
    }

    /** From LevelRenderEvents.COLLECT_SUBMITS. */
    public void submit(SubmitNodeCollector collector, PoseStack stack, Vec3 camera, Frustum frustum) {
        if (shown.isEmpty()) return;
        long now = ticks * TICK + (long) (Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(true) * TICK);
        shown.values().forEach(creature -> creature.submit(now, collector, stack, camera, frustum, library.pictures()));
    }

    /** {@code now}: the creature that is to look so, if it is shown already. */
    private Creature.Look look(ModelMessage.Appearance look, ModelFile file, Creature now) throws IOException {
        int bones = file.bones().size();
        Map<Integer, Creature.Change> changes = new HashMap<>();
        for (ModelMessage.Change c : look.changes()) {
            ModelFile from = c.model() == null ? file : library.ready(c.model());
            if (from == null) throw new IOException("a part of a model that isn't here");
            if (c.bone() >= bones || c.like() < -1 || c.like() >= from.bones().size()) throw new IOException("no bone " + c.bone() + " or " + c.like());
            changes.put(c.bone(), new Creature.Change(c.tint(), from, c.like()));
        }
        Creature.Look made = new Creature.Look(look.anchor(), look.x(), look.y(), look.z(), look.scale(), look.tint(), changes);
        long faces = made.faces(file), all = faces;
        int allBones = bones;
        for (Creature other : shown.values()) {
            if (other == now) continue;
            all += other.faces;
            allBones += other.file.bones().size();
        }
        if (faces > ModelFile.MAX_FACES || all > MAX_FACES_SHOWN || allBones > MAX_BONES_SHOWN) throw new IOException("too much to draw");
        return made;
    }

    private static List<Playing> playable(List<Playing> playing, ModelFile file) throws IOException {
        for (Playing p : playing) if (p.animation >= file.animations().size()) throw new IOException("no such animation");
        return playing;
    }
}
