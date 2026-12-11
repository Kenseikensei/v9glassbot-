package net.glassbot;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.GameMenuScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.Items;
import net.minecraft.text.Text;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The brain. Keeps a roster of villagers (loaded or not, with last-seen positions), and each time it is idle picks the
 * highest-priority job: eat > deposit > craft > restock > trade / travel to a far-away villager.
 */
final class Bot {
    static final class VState {
        long next;                 // when this villager can be visited again
        boolean interrupted;       // we left it half-done (out of emeralds / space) - come back first
        int fails, soldOutStreak, misses;
        double x, y, z;            // last seen position
        boolean hasPos;
    }

    private static final class View {
        final List<VillagerEntity> readyLoaded = new ArrayList<>();
        final List<UUID> readyFar = new ArrayList<>();
        int cooling, far, asleep, unknown;
    }

    final MinecraftClient mc = MinecraftClient.getInstance();
    final Config cfg = Config.load();
    final Walker walker = new Walker(mc, this::log);
    final Map<UUID, VState> villagers = new HashMap<>();
    final Set<UUID> selected = new HashSet<>();
    final Deque<String> logLines = new ArrayDeque<>();

    boolean running, openGui, singleShot;
    Jobs.Job job;
    Vec3d home;
    String task = "idle";
    String lastFailure = "none";
    int idle, totalGlass, visits, hud, housekeeping;
    long emeraldBackoff, craftBackoff, eatBackoff, lastRestock;
    long startMs, lastProgress, lastSummary, lastReport, lastActivity, lastFlush;
    int pauseTicks, wiggle, resumeCountdown;
    final Map<Long, Long> chestBackoff = new HashMap<>();   // per glass chest: don't retry before this time
    int lastSummaryGlass;
    boolean knownDirty;
    int slowTicks, goodStreak;               // adaptive extra click delay when the server is slow to answer
    UUID lastVisitId;                        // the villager we traded with last - the sweep continues from there
    int[] cachedCounts = { 0, 0, 0, 0 };    // villagers {ready, cooling, far away, asleep}
    BlockPos lastBlock;                      // what you were looking at when you ran a command / opened the GUI
    VillagerEntity lastVillager;
    private String lastStatus = "";
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss");

    Bot() {
        if (cfg.selected == null) cfg.selected = new ArrayList<>();
        if (cfg.known == null) cfg.known = new ArrayList<>();
        for (String s : cfg.selected) {
            try { selected.add(UUID.fromString(s)); } catch (Exception ignored) { }
        }
        for (String s : cfg.known) {              // remembered villager positions from earlier sessions
            try {
                String[] a = s.split(",");
                VState v = vs(UUID.fromString(a[0]));
                v.x = Double.parseDouble(a[1]);
                v.y = Double.parseDouble(a[2]);
                v.z = Double.parseDouble(a[3]);
                v.hasPos = true;
            } catch (Exception ignored) { }
        }
    }

    // ------------------------------------------------------------ roster
    VState vs(UUID id) { return villagers.computeIfAbsent(id, k -> new VState()); }
    VState state(VillagerEntity v) { return vs(v.getUuid()); }

    void progress() { lastProgress = System.currentTimeMillis(); }

    void addGlass(int g) {
        if (g <= 0) return;
        totalGlass += g;
        cfg.lifetimeGlass += g;
        knownDirty = true;
    }

    void backoffChest(BlockPos pos, long ms) { chestBackoff.put(pos.asLong(), System.currentTimeMillis() + ms); }

    /** First glass chest (in the order you added them) that isn't marked full right now. */
    private BlockPos nextGlassChest(long now) {
        for (BlockPos c : cfg.glassPositions()) {
            if (chestBackoff.getOrDefault(c.asLong(), 0L) <= now) return c;
        }
        return null;
    }

    void trackPos(VillagerEntity v) {
        VState s = state(v);
        double d = s.hasPos ? Math.hypot(Math.hypot(s.x - v.getX(), s.y - v.getY()), s.z - v.getZ()) : 99;
        if (d > 0.8) { s.x = v.getX(); s.y = v.getY(); s.z = v.getZ(); s.hasPos = true; knownDirty = true; }
    }

    void flushKnown() {
        if (!knownDirty) return;
        knownDirty = false;
        List<String> out = new ArrayList<>();
        for (Map.Entry<UUID, VState> e : villagers.entrySet()) {
            VState s = e.getValue();
            if (s.hasPos) out.add(e.getKey() + "," + s.x + "," + s.y + "," + s.z);
        }
        cfg.known = out;
        cfg.save();
    }

    /** Every villager entity the client currently has loaded. */
    Map<UUID, VillagerEntity> loadedVillagers() {
        Map<UUID, VillagerEntity> m = new HashMap<>();
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return m;
        Box box = new Box(p.getX() - 300, p.getY() - 150, p.getZ() - 300, p.getX() + 300, p.getY() + 150, p.getZ() + 300);
        for (VillagerEntity v : mc.world.getEntitiesByClass(VillagerEntity.class, box, e -> e.isAlive() && !e.isBaby())) m.put(v.getUuid(), v);
        return m;
    }

    boolean isLoaded(UUID id) { return loadedVillagers().containsKey(id); }

    /** Learns positions of villagers as they come into view (selected ones, or matching ones near the start point). */
    private void learnVisible(Map<UUID, VillagerEntity> loaded) {
        Vec3d c = center();
        for (VillagerEntity v : loaded.values()) {
            UUID id = v.getUuid();
            if (selected.contains(id) || villagers.containsKey(id)) { trackPos(v); continue; }
            if (cfg.onlySelected || !matchesProfession(v)) continue;
            if (Math.hypot(v.getX() - c.x, v.getZ() - c.z) <= cfg.radius && Math.abs(v.getY() - c.y) <= cfg.radius) trackPos(v);
        }
    }

    private List<UUID> eligibleIds() {
        return cfg.onlySelected ? new ArrayList<>(selected) : new ArrayList<>(villagers.keySet());
    }

    private View view(long now, Map<UUID, VillagerEntity> loaded) {
        View vw = new View();
        for (UUID id : eligibleIds()) {
            VState s = vs(id);
            VillagerEntity e = loaded.get(id);
            if (e == null) {
                vw.far++;
                if (!s.hasPos) vw.unknown++;
                else if (s.next <= now) vw.readyFar.add(id);
                continue;
            }
            if (s.next > now) { vw.cooling++; continue; }
            if (e.isSleeping()) { vw.asleep++; continue; }
            vw.readyLoaded.add(e);
        }
        return vw;
    }

    void refreshCounts() {
        if (mc.world == null || mc.player == null) { cachedCounts = new int[] { 0, 0, 0, 0 }; return; }
        long now = System.currentTimeMillis();
        View vw = view(now, loadedVillagers());
        cachedCounts = new int[] { vw.readyLoaded.size() + vw.readyFar.size(), vw.cooling, vw.far, vw.asleep };
    }

    private long secondsUntilNextReady(long now) {
        long best = Long.MAX_VALUE;
        for (UUID id : eligibleIds()) best = Math.min(best, vs(id).next);
        return best == Long.MAX_VALUE ? -1 : Math.max(0, (best - now) / 1000);
    }

    // ------------------------------------------------------------ timing
    int pingTicks() {
        try {
            var net = mc.getNetworkHandler();
            if (net != null && mc.player != null) {
                var e = net.getPlayerListEntry(mc.player.getUuid());
                if (e != null) return (int) Math.ceil(e.getLatency() / 50.0);
            }
        } catch (Exception ignored) { }
        return 2;
    }

    /** Ticks to wait between inventory clicks: enough for the server's answer to come back, plus any learned slowdown. */
    int clickDelay() { return Math.max(cfg.clickDelayTicks, pingTicks() + 3) + slowTicks; }

    void slower() {
        if (slowTicks < 10) { slowTicks += 2; say("the server is slow to react - slowing the clicks down a little"); }
    }

    void tradeOk() {
        if (++goodStreak >= 15) { goodStreak = 0; if (slowTicks > 0) slowTicks--; }
    }

    // ------------------------------------------------------------ messages
    /** Goes to the GUI log only. */
    void log(String s) {
        logLines.addLast(clock.format(new Date()) + " " + s);
        while (logLines.size() > 80) logLines.removeFirst();
    }

    /** Goes to the GUI log and (if enabled) chat. */
    void say(String s) {
        log(s);
        if (cfg.chat && mc.player != null) mc.player.sendMessage(Text.literal("[GlassBot] " + s), false);
    }

    List<String> recentLog(int n) {
        List<String> all = new ArrayList<>(logLines);
        return all.subList(Math.max(0, all.size() - n), all.size());
    }

    void dumpLog() {
        if (mc.player == null) return;
        for (String l : recentLog(15)) mc.player.sendMessage(Text.literal("[GlassBot log] " + l), false);
    }

    private void status(String s) {
        task = s;
        if (!s.equals(lastStatus)) { lastStatus = s; say(s); }
    }

    private static long secs(long t) { return Math.max(0, (t - System.currentTimeMillis()) / 1000); }

    /** One-line snapshot of everything that matters; used by /glassbot report and the stall watchdog. */
    String report() {
        ClientPlayerEntity p = mc.player;
        if (p == null) return "";
        long now = System.currentTimeMillis();
        int chestsReady = 0;
        for (BlockPos c : cfg.glassPositions()) if (chestBackoff.getOrDefault(c.asLong(), 0L) <= now) chestsReady++;
        return "task=" + task
                + ", health=" + (int) p.getHealth()
                + ", hunger=" + p.getHungerManager().getFoodLevel() + (Jobs.EatJob.bestFood(p) >= 0 ? " (has food)" : " (NO FOOD)")
                + ", emeralds=" + Util.count(p, Items.EMERALD) + ", blocks=" + Util.count(p, Items.EMERALD_BLOCK)
                + ", glass=" + Util.count(p, Items.GLASS) + ", free slots=" + Util.freeSlots(p)
                + ", emerald chest " + (cfg.emeraldChest != null ? "set" : "UNSET") + " (retry in " + secs(emeraldBackoff) + "s)"
                + ", glass chests " + cfg.glassChests.size() + " (" + chestsReady + " not full)"
                + ", villagers: " + cachedCounts[0] + " ready, " + cachedCounts[1] + " cooling, " + cachedCounts[2]
                + " far away, " + cachedCounts[3] + " asleep, " + selected.size() + " selected"
                + (cfg.onlySelected ? " (only selected)" : "")
                + ", click delay " + clickDelay() + " ticks"
                + ", last failure: " + lastFailure;
    }

    // ------------------------------------------------------------ start / stop / test
    void start() {
        if (mc.player == null) return;
        if (running) { say("already running"); return; }
        if (cfg.onlySelected && selected.isEmpty()) {
            say("\"only selected\" is ON but no villagers are selected. Select some first (/glassbot add) or turn it off.");
            return;
        }
        home = new Vec3d(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        if (cfg.glassChests.isEmpty()) say("warning: no glass chest set");
        if (cfg.emeraldChest == null) say("warning: emerald chest not set");
        running = true;
        singleShot = false;
        idle = 0;
        emeraldBackoff = craftBackoff = eatBackoff = 0;
        chestBackoff.clear();
        slowTicks = 0;
        wiggle = 0;
        lastVisitId = null;
        lastStatus = "";
        startMs = lastProgress = lastSummary = lastReport = lastActivity = lastFlush = System.currentTimeMillis();
        cfg.wasRunning = true;
        cfg.save();
        say("started. " + (cfg.onlySelected ? selected.size() + " selected villagers" : "Searching around you (radius " + cfg.radius + ")") + ".");
    }

    void stop(String why) {
        boolean was = running;
        boolean wasTest = singleShot;
        running = false;
        singleShot = false;
        if (was && !wasTest && !"disconnected".equals(why)) { cfg.wasRunning = false; cfg.save(); }   // a disconnect keeps auto-resume armed
        if (job != null) job.abort();
        job = null;
        walker.stop();
        mc.options.useKey.setPressed(false);
        mc.options.jumpKey.setPressed(false);
        task = "idle";
        flushKnown();
        if (was) say("stopped (" + why + "). Glass bought this session: " + totalGlass + " (all time: " + cfg.lifetimeGlass + ")");
    }

    void toggle() { if (running) stop("manual"); else start(); }

    /** Called when we (re)join a server. With auto-resume on, the bot starts again by itself after ~10 seconds. */
    void onJoin() {
        job = null;
        walker.stop();
        if (cfg.autoResume && cfg.wasRunning && !running) resumeCountdown = 200;
    }

    /** Diagnostic: trade once with the villager you are looking at, logging every step. */
    void testVillager(boolean fresh) {
        if (mc.player == null) return;
        if (running) { say("stop the bot first"); return; }
        if (fresh) captureTargets();
        if (lastVillager == null) { say("look directly at a villager first"); return; }
        home = new Vec3d(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        running = true;
        singleShot = true;
        idle = 0;
        task = "testing one villager";
        say("test: " + Util.count(mc.player, Items.EMERALD) + " emeralds, " + Util.freeSlots(mc.player) + " free slots");
        job = new Jobs.TradeJob(this, lastVillager);
    }

    /** Diagnostic: run one chest job (withdraw or deposit), logging every step. */
    void testChest(boolean emerald) {
        if (mc.player == null) return;
        if (running) { say("stop the bot first"); return; }
        List<BlockPos> glass = cfg.glassPositions();
        BlockPos pos = emerald ? Config.pos(cfg.emeraldChest) : (glass.isEmpty() ? null : glass.get(0));
        if (pos == null) { say((emerald ? "emerald" : "glass") + " chest is not set yet"); return; }
        home = new Vec3d(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        running = true;
        singleShot = true;
        idle = 0;
        task = "testing the " + (emerald ? "emerald" : "glass") + " chest";
        job = emerald ? new Jobs.RestockJob(this, pos) : new Jobs.DepositJob(this, pos);
    }

    // ------------------------------------------------------------ chests
    void captureTargets() {
        lastBlock = null;
        lastVillager = null;
        HitResult h = mc.crosshairTarget;
        if (h instanceof BlockHitResult b && b.getType() == HitResult.Type.BLOCK) lastBlock = b.getBlockPos();
        if (h instanceof EntityHitResult e && e.getEntity() instanceof VillagerEntity v) lastVillager = v;
    }

    /** fresh = use the live crosshair (commands); otherwise use what was captured when the GUI opened. */
    void setChest(boolean emerald, boolean fresh) {
        if (fresh) captureTargets();
        if (lastBlock == null) { say("look directly at the chest first"); return; }
        int[] a = { lastBlock.getX(), lastBlock.getY(), lastBlock.getZ() };
        if (emerald) cfg.emeraldChest = a;
        else { cfg.glassChests = new ArrayList<>(); cfg.glassChests.add(a); chestBackoff.clear(); }
        cfg.save();
        say((emerald ? "emerald chest" : "glass chest (the only one now)") + " set to " + a[0] + " " + a[1] + " " + a[2]);
    }

    /** Adds another deposit chest. The bot fills them in the order added and moves on when one is full. */
    void addGlassChest(boolean fresh) {
        if (fresh) captureTargets();
        if (lastBlock == null) { say("look directly at the chest first"); return; }
        for (int[] c : cfg.glassChests) {
            if (c[0] == lastBlock.getX() && c[1] == lastBlock.getY() && c[2] == lastBlock.getZ()) { say("that chest is already in the list"); return; }
        }
        cfg.glassChests.add(new int[] { lastBlock.getX(), lastBlock.getY(), lastBlock.getZ() });
        cfg.save();
        say("added glass chest #" + cfg.glassChests.size() + " at " + lastBlock.toShortString());
    }

    void clearGlassChests() {
        cfg.glassChests = new ArrayList<>();
        chestBackoff.clear();
        cfg.save();
        say("glass chests cleared - add them again with /glassbot glasschest and /glassbot addglasschest");
    }

    // ------------------------------------------------------------ villager selection
    void saveSelection() {
        cfg.selected = new ArrayList<>();
        for (UUID u : selected) cfg.selected.add(u.toString());
        cfg.save();
        knownDirty = true;
        flushKnown();
    }

    /** Selecting a villager switches the bot to "only selected" mode, so every villager you add gets bought from. */
    void selectVillager(VillagerEntity v, boolean add) {
        if (v == null) { say("look directly at a villager first"); return; }
        if (add) {
            selected.add(v.getUuid());
            trackPos(v);
            if (!cfg.onlySelected) { cfg.onlySelected = true; say("now trading ONLY with villagers you add"); }
        } else {
            selected.remove(v.getUuid());
        }
        saveSelection();
        say((add ? "added" : "removed") + " a villager (" + selected.size() + " selected)");
    }

    void selectLooked(boolean add) { captureTargets(); selectVillager(lastVillager, add); }

    void selectNear(int r) {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return;
        Box box = new Box(p.getX() - r, p.getY() - r, p.getZ() - r, p.getX() + r, p.getY() + r, p.getZ() + r);
        List<VillagerEntity> list = mc.world.getEntitiesByClass(VillagerEntity.class, box,
                v -> v.isAlive() && !v.isBaby() && matchesProfession(v));
        for (VillagerEntity v : list) { selected.add(v.getUuid()); trackPos(v); }
        if (!list.isEmpty() && !cfg.onlySelected) { cfg.onlySelected = true; say("now trading ONLY with villagers you add"); }
        saveSelection();
        say("added " + list.size() + " villagers within " + r + " blocks (" + selected.size() + " selected)");
    }

    void clearSelection() { selected.clear(); saveSelection(); say("selection cleared"); }

    /** Matches the profession name against the villager's data text, so it works regardless of API shape. */
    boolean matchesProfession(VillagerEntity v) {
        if (cfg.profession == null || cfg.profession.isEmpty()) return true;
        return v.getVillagerData().toString().toLowerCase().contains(cfg.profession.toLowerCase());
    }

    String describe() {
        return (running ? "running" : "stopped") + ", glass bought: " + totalGlass
                + ", emerald chest: " + (cfg.emeraldChest == null ? "unset" : "set")
                + ", glass chests: " + cfg.glassChests.size()
                + ", only selected: " + cfg.onlySelected + " (" + selected.size() + " selected)"
                + ", emerald blocks: " + cfg.useEmeraldBlocks
                + ", profession filter: " + (cfg.profession == null || cfg.profession.isEmpty() ? "any" : cfg.profession)
                + ", anti-AFK: " + cfg.antiAfk + ", auto-resume: " + cfg.autoResume + ", all-time glass: " + cfg.lifetimeGlass;
    }

    int glassPerMin() {
        if (startMs == 0) return 0;
        double mins = Math.max(0.5, (System.currentTimeMillis() - startMs) / 60000.0);
        return (int) (totalGlass / mins);
    }

    // ------------------------------------------------------------ main loop
    void tick() {
        if (resumeCountdown > 0 && mc.player != null && --resumeCountdown == 0) { log("auto-resuming after reconnect"); start(); }
        if (openGui && mc.currentScreen == null) { openGui = false; mc.setScreen(new BotScreen(this)); }
        if (!running) return;
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) { running = false; job = null; return; }
        if (p.isDead()) { stop("you died"); return; }
        if (p.getHealth() <= cfg.stopHealth) { stop("health is low (" + (int) p.getHealth() + ") - stopped so you don't die while AFK"); return; }
        long nowMs = System.currentTimeMillis();

        // Tabbing out opens the pause menu, which would freeze the bot's decisions - close it after 1.5 s.
        if (cfg.closePauseMenu && mc.currentScreen instanceof GameMenuScreen) {
            if (++pauseTicks > 30) { pauseTicks = 0; mc.setScreen(null); }
        } else pauseTicks = 0;

        if (++hud >= 20) {   // action-bar status line, once a second
            hud = 0;
            p.sendMessage(Text.literal("GlassBot: " + task + " | glass " + totalGlass + " (~" + glassPerMin() + "/min)"), true);
        }
        if (++housekeeping >= 100) { housekeeping = 0; housekeeping(nowMs); }

        // hungry during a long walk: stop walking and eat first
        if (job instanceof Jobs.TravelJob && p.getHungerManager().getFoodLevel() <= cfg.eatBelow && Jobs.EatJob.bestFood(p) >= 0) {
            job.abort();
            job = null;
        }
        antiAfk(nowMs, p);

        if (job != null) {
            Jobs.R r;
            try {
                r = job.tick();
            } catch (Exception e) {
                say("error: " + e);
                r = Jobs.R.FAILED;
                job.abort();
            }
            if (r != Jobs.R.RUNNING) {
                if (r == Jobs.R.FAILED && job instanceof Jobs.EatJob) {
                    eatBackoff = System.currentTimeMillis() + 30_000;
                    say("could not eat - is the food edible? Trying again in 30s");
                }
                job = null;
                walker.stop();
                idle = 5;
                if (singleShot) stop("test finished - see the log in /glassbot gui");
            }
            return;
        }
        if (idle > 0) { idle--; return; }
        if (mc.currentScreen != null) return;     // you opened a menu yourself; don't fight it
        try { decide(p); } catch (Exception e) { say("error: " + e); idle = 100; }
    }

    /** While waiting (no job running) do a tiny jump + turn every ~25 s so AFK plugins see activity. */
    private void antiAfk(long now, ClientPlayerEntity p) {
        if (wiggle > 0) { if (--wiggle == 0) mc.options.jumpKey.setPressed(false); return; }
        if (job != null || mc.currentScreen != null) { lastActivity = now; return; }
        if (!cfg.antiAfk || now - lastActivity < 25_000 || !p.isOnGround()) return;
        lastActivity = now;
        p.setYaw(p.getYaw() + 25f);
        mc.options.jumpKey.setPressed(true);
        wiggle = 3;
    }

    private void housekeeping(long now) {
        if (now - lastFlush > 30_000) { lastFlush = now; flushKnown(); }
        refreshCounts();
        if (totalGlass > lastSummaryGlass && now - lastSummary > 60_000) {
            lastSummary = now;
            lastSummaryGlass = totalGlass;
            say("bought " + totalGlass + " glass so far (~" + glassPerMin() + "/min)");
        }
        // stall watchdog: villagers are ready but nothing has happened for 4 minutes -> say why
        boolean benign = cachedCounts[0] == 0 && cachedCounts[3] == 0;     // everyone just on cooldown / asleep
        if (!benign && now - lastProgress > 240_000 && now - lastReport > 240_000) {
            lastReport = now;
            say("no progress for 4 minutes: " + report());
        }
    }

    private void startJob(String taskName, Jobs.Job j) { task = taskName; job = j; lastStatus = ""; }

    private void decide(ClientPlayerEntity p) {
        long now = System.currentTimeMillis();
        int food = p.getHungerManager().getFoodLevel();

        // 1. hunger (food is expected to always be in the inventory)
        if (food <= cfg.eatBelow && now > eatBackoff) {
            if (Jobs.EatJob.bestFood(p) >= 0) { startJob("eating", new Jobs.EatJob(this)); return; }
            if (food <= 6) { status("out of food - paused. Put food in your inventory."); idle = 200; return; }
        }

        Map<UUID, VillagerEntity> loaded = loadedVillagers();
        learnVisible(loaded);
        View vw = view(now, loaded);
        boolean haveWork = !vw.readyLoaded.isEmpty() || !vw.readyFar.isEmpty();

        int glass = Util.count(p, Items.GLASS), em = Util.count(p, Items.EMERALD);
        int blocks = Util.count(p, Items.EMERALD_BLOCK);
        int equiv = em + 9 * blocks;
        BlockPos ec = Config.pos(cfg.emeraldChest);
        BlockPos gc = nextGlassChest(now);                                  // first glass chest that isn't full
        boolean allChestsFull = !cfg.glassChests.isEmpty() && gc == null;

        boolean wantRestock = ec != null && equiv < cfg.lowEmeralds && now > emeraldBackoff;
        boolean wantCraft = cfg.useEmeraldBlocks && blocks > 0 && em < cfg.lowEmeralds && now > craftBackoff;

        // 2. glass chest: when nearly full - or during downtime, when there's nothing to buy anyway
        int depositAt = cfg.minFreeSlots;
        if (cfg.useEmeraldBlocks && (wantRestock || wantCraft)) depositAt = Math.max(depositAt, 11);   // emerald blocks need room
        boolean downtimeDeposit = !haveWork && glass >= 128;
        if (gc != null && glass > 0 && (Util.freeSlots(p) <= depositAt || downtimeDeposit)) {
            startJob("depositing glass", new Jobs.DepositJob(this, gc));
            return;
        }
        // 3. turn emerald blocks into emeralds
        if (wantCraft && Jobs.CraftJob.canCraft(p)) { startJob("crafting emeralds", new Jobs.CraftJob(this)); return; }
        // 4. emerald chest: when low - or topping up during downtime
        boolean topUp = !haveWork && ec != null && equiv < cfg.withdrawAmount / 2 && now > emeraldBackoff && now - lastRestock > 120_000;
        if (wantRestock || topUp) { startJob("getting emeralds", new Jobs.RestockJob(this, ec)); return; }

        if (em == 0) {
            status(blocks > 0 ? "emerald blocks need more free inventory space to craft - waiting" : "no emeralds - waiting");
            idle = 100;
            return;
        }
        if (Util.freeSlots(p) == 0 || Util.roomFor(p, Items.GLASS) < 4) {
            status(allChestsFull ? "inventory full and every glass chest is full - waiting for the hoppers to empty them"
                    : "inventory full - waiting for the glass chest");
            idle = 100;
            return;
        }

        // 5. buy from a villager in view, or walk to where the next one was last seen.
        //    Order: unfinished villagers first, then the rest of the line we were working on, nearest to the last one.
        Map<UUID, Integer> cl = clusters();
        VState lv = lastVisitId == null ? null : vs(lastVisitId);
        Vec3d ref = lv != null && lv.hasPos ? new Vec3d(lv.x, lv.y, lv.z) : new Vec3d(p.getX(), p.getY(), p.getZ());
        Integer refCl = lastVisitId == null ? null : cl.get(lastVisitId);
        if (!vw.readyLoaded.isEmpty()) {
            VillagerEntity target = pickReachable(vw.readyLoaded, now, cl, ref, refCl);
            if (target != null) { startJob("trading", new Jobs.TradeJob(this, target)); return; }
        }
        if (!vw.readyFar.isEmpty()) {
            UUID nearest = null;
            double best = Double.MAX_VALUE;
            for (UUID id : vw.readyFar) {
                double r = rank(id, cl, ref, refCl);
                if (r < best) { best = r; nearest = id; }
            }
            startJob("walking to the next villagers", new Jobs.TravelJob(this, nearest));
            return;
        }

        // nothing to do right now
        if (eligibleIds().isEmpty()) {
            status(cfg.onlySelected ? "no villagers selected - use /glassbot add"
                    : "no matching villagers found near where you started - try /glassbot profession any, or /glassbot add");
        } else if (vw.unknown > 0 && vw.readyLoaded.isEmpty() && vw.readyFar.isEmpty() && vw.cooling == 0) {
            status(vw.unknown + " added villagers haven't been seen yet - walk near them once so the bot learns where they are");
        } else if (vw.asleep > 0 && vw.readyLoaded.isEmpty()) {
            status("villagers are asleep - waiting for morning");
        } else {
            status("all villagers on cooldown - waiting for restock");
            long s = secondsUntilNextReady(now);
            if (s >= 0) task = task + " (next in " + s + "s)";
        }
        idle = 40;
    }

    private Vec3d center() {
        if (home != null) return home;
        ClientPlayerEntity p = mc.player;
        return new Vec3d(p.getX(), p.getY(), p.getZ());
    }

    private Vec3d centerOf(VillagerEntity v) { return new Vec3d(v.getX(), v.getY() + v.getHeight() * 0.5, v.getZ()); }

    // ---- sweep ordering -------------------------------------------------------------------------------
    /** Groups villagers into "lines": neighbours within ~3 blocks are one group. */
    private Map<UUID, Integer> clusters() {
        List<UUID> ids = new ArrayList<>();
        for (UUID id : eligibleIds()) if (vs(id).hasPos) ids.add(id);
        int n = ids.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        for (int i = 0; i < n; i++) {
            VState a = vs(ids.get(i));
            for (int j = i + 1; j < n; j++) {
                VState c = vs(ids.get(j));
                if (Math.hypot(a.x - c.x, a.z - c.z) <= 3.2 && Math.abs(a.y - c.y) <= 3.0) union(parent, i, j);
            }
        }
        Map<UUID, Integer> out = new HashMap<>();
        for (int i = 0; i < n; i++) out.put(ids.get(i), find(parent, i));
        return out;
    }

    private static int find(int[] p, int i) { while (p[i] != i) { p[i] = p[p[i]]; i = p[i]; } return i; }
    private static void union(int[] p, int a, int b) { int ra = find(p, a), rb = find(p, b); if (ra != rb) p[ra] = rb; }

    /** Lower = visit sooner: unfinished first, then same line as the last villager, then closest to the last villager. */
    private double rank(UUID id, Map<UUID, Integer> cl, Vec3d ref, Integer refCl) {
        VState s = vs(id);
        double d = s.hasPos ? Math.hypot(s.x - ref.x, s.z - ref.z) + Math.abs(s.y - ref.y) : 10_000;
        if (!s.interrupted) d += 1_000_000;
        if (refCl == null || !refCl.equals(cl.get(id))) d += 100_000;
        return d;
    }

    /** Takes the first villager in sweep order that has a walkable route; skips unreachable ones for a while. */
    private VillagerEntity pickReachable(List<VillagerEntity> ready, long now, Map<UUID, Integer> cl, Vec3d ref, Integer refCl) {
        ClientPlayerEntity p = mc.player;
        List<VillagerEntity> order = ready.stream()
                .sorted(Comparator.<VillagerEntity>comparingDouble(v -> rank(v.getUuid(), cl, ref, refCl)))
                .limit(6)
                .toList();
        Vec3d from = new Vec3d(p.getX(), p.getY(), p.getZ());
        for (VillagerEntity v : order) {
            Pathfinder.Result r = walker.pathfinder().find(mc.world, p, from, centerOf(v), 3.8);
            if (r.goal) return v;
        }
        if (!order.isEmpty()) {
            for (VillagerEntity v : order) state(v).next = now + 45_000;
            log("no walkable route to the next " + order.size() + " villagers - skipping them for 45s");
        }
        return null;
    }
}
