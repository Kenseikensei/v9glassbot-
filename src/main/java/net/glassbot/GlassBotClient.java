package net.glassbot;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class GlassBotClient implements ClientModInitializer {
    static Bot bot;

    @Override
    public void onInitializeClient() {
        bot = new Bot();
        ClientTickEvents.END_CLIENT_TICK.register(client -> bot.tick());
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> bot.onJoin());
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> bot.stop("disconnected"));
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> register(dispatcher));
    }

    private static void register(CommandDispatcher<FabricClientCommandSource> d) {
        d.register(literal("glassbot")
                .then(literal("start").executes(c -> { bot.start(); return 1; }))
                .then(literal("stop").executes(c -> { bot.stop("manual"); return 1; }))
                .then(literal("status").executes(c -> { bot.say(bot.describe()); return 1; }))
                .then(literal("report").executes(c -> { bot.say(bot.report()); return 1; }))
                .then(literal("log").executes(c -> { bot.dumpLog(); return 1; }))
                .then(literal("gui").executes(c -> { bot.captureTargets(); bot.openGui = true; return 1; }))
                .then(literal("test").executes(c -> { bot.testVillager(true); return 1; }))
                .then(literal("testchest")
                        .then(literal("emerald").executes(x -> { bot.testChest(true); return 1; }))
                        .then(literal("glass").executes(x -> { bot.testChest(false); return 1; })))
                // chests
                .then(literal("emeraldchest").executes(c -> { bot.setChest(true, true); return 1; }))
                .then(literal("glasschest").executes(c -> { bot.setChest(false, true); return 1; }))
                .then(literal("addglasschest").executes(c -> { bot.addGlassChest(true); return 1; }))
                .then(literal("clearglasschests").executes(c -> { bot.clearGlassChests(); return 1; }))
                // villagers
                .then(literal("add").executes(c -> { bot.selectLooked(true); return 1; }))
                .then(literal("remove").executes(c -> { bot.selectLooked(false); return 1; }))
                .then(literal("clearselection").executes(c -> { bot.clearSelection(); return 1; }))
                .then(literal("selectnear").then(argument("blocks", IntegerArgumentType.integer(1, 200)).executes(c -> {
                    bot.selectNear(IntegerArgumentType.getInteger(c, "blocks"));
                    return 1;
                })))
                // settings
                .then(toggle("only", v -> bot.cfg.onlySelected = v, "only trade with added villagers"))
                .then(toggle("blocks", v -> bot.cfg.useEmeraldBlocks = v, "craft emerald blocks"))
                .then(toggle("chat", v -> bot.cfg.chat = v, "chat messages"))
                .then(toggle("antiafk", v -> bot.cfg.antiAfk = v, "anti-AFK wiggle"))
                .then(toggle("autoresume", v -> bot.cfg.autoResume = v, "auto-resume after reconnect"))
                .then(toggle("closepause", v -> bot.cfg.closePauseMenu = v, "close the pause menu while running"))
                .then(literal("radius").then(argument("blocks", IntegerArgumentType.integer(2, 200)).executes(c -> {
                    bot.cfg.radius = IntegerArgumentType.getInteger(c, "blocks");
                    bot.cfg.save();
                    bot.say("radius = " + bot.cfg.radius);
                    return 1;
                })))
                .then(literal("lowemeralds").then(argument("n", IntegerArgumentType.integer(1, 2000)).executes(c -> {
                    bot.cfg.lowEmeralds = IntegerArgumentType.getInteger(c, "n");
                    bot.cfg.save();
                    bot.say("restock below " + bot.cfg.lowEmeralds + " emeralds");
                    return 1;
                })))
                .then(literal("stophealth").then(argument("hp", IntegerArgumentType.integer(0, 19)).executes(c -> {
                    bot.cfg.stopHealth = IntegerArgumentType.getInteger(c, "hp");
                    bot.cfg.save();
                    bot.say("the bot stops if your health drops to " + bot.cfg.stopHealth + " or below (2 = one heart)");
                    return 1;
                })))
                .then(literal("profession").then(argument("name", StringArgumentType.word()).executes(c -> {
                    String n = StringArgumentType.getString(c, "name");
                    bot.cfg.profession = n.equalsIgnoreCase("any") ? "" : n.toLowerCase();
                    bot.cfg.save();
                    bot.say("profession filter = " + (bot.cfg.profession.isEmpty() ? "any" : bot.cfg.profession));
                    return 1;
                }))));
    }

    private interface Setter { void set(boolean v); }

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<FabricClientCommandSource> toggle(String name, Setter setter, String what) {
        return literal(name).then(argument("on", BoolArgumentType.bool()).executes(c -> {
            boolean v = BoolArgumentType.getBool(c, "on");
            setter.set(v);
            bot.cfg.save();
            bot.say(what + ": " + (v ? "ON" : "OFF"));
            return 1;
        }));
    }
}
