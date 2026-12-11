package net.glassbot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Saved to .minecraft/config/glassbot.json */
final class Config {
    int[] emeraldChest;                              // {x,y,z} or null
    int[] glassChest;                                // legacy single chest - migrated into glassChests on load
    List<int[]> glassChests = new ArrayList<>();     // deposit chests, tried in this order (add more with /glassbot addglasschest)
    int radius = 12;             // villagers within this many blocks of where you typed /glassbot start
    int lowEmeralds = 32;        // restock below this
    int withdrawAmount = 256;    // emeralds to hold after a restock
    int minFreeSlots = 2;        // deposit glass when free slots <= this
    int eatBelow = 14;           // eat when food level <= this (max 20)
    int restockMinutes = 10;     // cooldown after a villager is sold out
    int clickDelayTicks = 3;     // minimum ticks between inventory clicks (20 ticks = 1s); raised automatically for high ping
    String profession = "librarian";   // job filter used when NOT in "only selected" mode; "" = any
    boolean useEmeraldBlocks = true;   // take emerald blocks from the chest and craft them into emeralds
    boolean onlySelected = false;      // trade only with villagers you selected
    boolean chat = true;               // show GlassBot messages in chat (the GUI log always shows them)
    boolean antiAfk = true;            // small jump + turn every ~25s while waiting, so the server doesn't AFK-kick you
    boolean closePauseMenu = true;     // close the pause menu that opens when you tab out (otherwise the bot freezes)
    boolean autoResume = false;        // after reconnecting (needs an auto-reconnect mod) start again by itself
    boolean wasRunning = false;        // remembered across sessions for autoResume
    int stopHealth = 6;                // stop the bot if health drops to this or below (6 = 3 hearts)
    long lifetimeGlass = 0;            // total glass bought across all sessions
    List<String> selected = new ArrayList<>();   // UUIDs of selected villagers
    List<String> known = new ArrayList<>();      // "uuid,x,y,z" last seen positions (so the bot can walk back to far-away villagers)

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    static Path path() { return FabricLoader.getInstance().getConfigDir().resolve("glassbot.json"); }

    static Config load() {
        Config c = null;
        try {
            if (Files.exists(path())) c = GSON.fromJson(Files.readString(path()), Config.class);
        } catch (Exception ignored) { }
        if (c == null) c = new Config();
        c.migrate();
        return c;
    }

    private void migrate() {
        if (glassChests == null) glassChests = new ArrayList<>();
        if (glassChest != null) {
            if (glassChests.isEmpty()) glassChests.add(glassChest);
            glassChest = null;
        }
        if (selected == null) selected = new ArrayList<>();
        if (known == null) known = new ArrayList<>();
        if (profession == null) profession = "";
    }

    void save() {
        try { Files.writeString(path(), GSON.toJson(this)); } catch (IOException ignored) { }
    }

    static BlockPos pos(int[] a) { return a == null || a.length < 3 ? null : new BlockPos(a[0], a[1], a[2]); }

    List<BlockPos> glassPositions() {
        List<BlockPos> out = new ArrayList<>();
        for (int[] a : glassChests) {
            BlockPos p = pos(a);
            if (p != null) out.add(p);
        }
        return out;
    }
}
