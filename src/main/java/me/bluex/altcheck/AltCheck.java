package me.bluex.altcheck;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AltCheck implements ClientModInitializer {
    private static final Pattern HEADER = Pattern.compile("possible alt accounts for (\\S+)");
    private static final Pattern MATCH = Pattern.compile("^\\s*-\\s*(\\S+)\\s*\\((\\d+)% match\\)");
    private static final Pattern NAME = Pattern.compile("\\.?[A-Za-z0-9_]{2,16}");
    private static final int TIMEOUT = 200; // ticks (10s), high ping safe

    private enum Step { IDLE, NEXT, WAIT_ALT, WAIT_STATS }

    private static final class Result {
        final String name;
        final Map<String, Integer> alts = new LinkedHashMap<>();
        double playtimeHours = -1, money = -1, broken = -1;
        Result(String name) { this.name = name; }
    }

    private final Deque<String> queue = new ArrayDeque<>();
    private final List<Result> results = new ArrayList<>();
    private final Set<String> scanned = new HashSet<>();
    private final Properties cfg = new Properties();
    private Step step = Step.IDLE;
    private Result current;
    private int ticks, quiet, pause;
    private boolean sawHeader;

    @Override
    public void onInitializeClient() {
        loadConfig();
        KeyMapping.Category category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath("altcheck", "main"));
        KeyMapping key = KeyBindingHelper.registerKeyBinding(
                new KeyMapping("key.altcheck.scan", InputConstants.Type.KEYSYM, 297 /* F8 */, category));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                ClientCommandManager.literal("altcheck")
                        .then(ClientCommandManager.literal("near").executes(c -> { start(false); return 1; }))
                        .then(ClientCommandManager.literal("all").executes(c -> { start(true); return 1; }))
                        .then(ClientCommandManager.literal("stop").executes(c -> { finish(); return 1; }))));

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay) onChat(message.getString());
        });

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (key.consumeClick()) {
                if (step == Step.IDLE) start(false); else finish();
            }
            tick(mc);
        });
    }

    private void start(boolean all) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || step != Step.IDLE) return;
        Set<String> names = new LinkedHashSet<>();
        if (all) {
            mc.player.connection.getOnlinePlayers().forEach(p -> names.add(p.getProfile().name()));
        } else {
            mc.level.players().forEach(p -> names.add(p.getGameProfile().name()));
        }
        names.remove(mc.player.getGameProfile().name());
        names.removeIf(n -> !NAME.matcher(n).matches());
        queue.clear();
        results.clear();
        scanned.clear();
        queue.addAll(names);
        names.forEach(n -> scanned.add(n.toLowerCase(Locale.ROOT)));
        step = Step.NEXT;
        pause = 0;
        say("Checking " + names.size() + " players... (F8 = stop)");
    }

    private void tick(Minecraft mc) {
        if (step == Step.IDLE) return;
        if (mc.player == null) { step = Step.IDLE; return; }
        ticks++;
        switch (step) {
            case NEXT -> {
                if (pause-- > 0 || mc.screen != null) return;
                String name = queue.poll();
                if (name == null) { finish(); return; }
                current = new Result(name);
                sawHeader = false;
                ticks = 0;
                quiet = 0;
                step = Step.WAIT_ALT;
                mc.player.connection.sendCommand("alt " + name);
            }
            case WAIT_ALT -> {
                if ((sawHeader && ++quiet > 30) || ticks > TIMEOUT) {
                    ticks = 0;
                    step = Step.WAIT_STATS;
                    mc.player.connection.sendCommand("stats " + current.name);
                }
            }
            case WAIT_STATS -> {
                boolean done = false;
                if (mc.screen instanceof AbstractContainerScreen<?> screen) {
                    String title = plain(screen.getTitle().getString());
                    if (title.contains("stats") && title.contains(current.name.toLowerCase(Locale.ROOT))) {
                        readStats(screen);
                        done = current.playtimeHours >= 0 && current.broken >= 0 && current.money >= 0;
                        if (done || ticks > TIMEOUT) mc.player.closeContainer();
                    }
                }
                if (done || ticks > TIMEOUT) {
                    results.add(current);
                    step = Step.NEXT;
                    pause = number("delayTicks").intValue();
                    say(current.name + " ok (" + queue.size() + " left)");
                }
            }
            default -> { }
        }
    }

    private void onChat(String text) {
        if (step != Step.WAIT_ALT) return;
        for (String line : text.split("\n")) {
            String clean = line.replaceAll("\u00a7.", "");
            Matcher h = HEADER.matcher(plain(clean));
            if (h.find()) {
                sawHeader = h.group(1).equalsIgnoreCase(current.name);
                quiet = 0;
                continue;
            }
            Matcher m = MATCH.matcher(clean);
            if (sawHeader && m.find()) {
                current.alts.put(m.group(1), Integer.parseInt(m.group(2)));
                quiet = 0;
            }
        }
    }

    private void readStats(AbstractContainerScreen<?> screen) {
        for (Slot slot : screen.getMenu().slots) {
            ItemStack stack = slot.getItem();
            if (stack.isEmpty()) continue;
            ItemLore lore = stack.get(DataComponents.LORE);
            if (lore == null || lore.lines().isEmpty()) continue;
            String label = plain(stack.getHoverName().getString()).trim();
            String value = plain(lore.lines().get(0).getString()).trim();
            switch (label) {
                case "playtime" -> current.playtimeHours = hours(value);
                case "money" -> current.money = amount(value);
                case "blocks broken" -> current.broken = amount(value);
                default -> { }
            }
        }
    }

    /** Lower-cases, strips colour codes and turns small-caps letters into normal ones. */
    private static String plain(String s) {
        String from = "\u1d00\u0299\u1d04\u1d05\u1d07\ua730\u0262\u029c\u026a\u1d0a\u1d0b\u029f\u1d0d\u0274\u1d0f\u1d18\u01eb\u0280\ua731\u0455\u1d1b\u1d1c\u1d20\u1d21\u028f\u1d22";
        String to = "abcdefghijklmnopqrsstuvwyz";
        StringBuilder out = new StringBuilder();
        for (char c : s.replaceAll("\u00a7.", "").toCharArray()) {
            int i = from.indexOf(c);
            out.append(i >= 0 ? to.charAt(i) : Character.toLowerCase(c));
        }
        return out.toString();
    }

    /** "1.41b" -> 1410000000, "86.01k" -> 86010. Returns -1 if unreadable. */
    private static double amount(String s) {
        Matcher m = Pattern.compile("([0-9][0-9,]*\\.?[0-9]*)\\s*([kmbt]?)").matcher(s);
        if (!m.find()) return -1;
        double v = Double.parseDouble(m.group(1).replace(",", ""));
        int power = " kmbt".indexOf(m.group(2).isEmpty() ? " " : m.group(2));
        return v * Math.pow(1000, power);
    }

    /** "20d 16h" -> 496. Returns -1 if unreadable. */
    private static double hours(String s) {
        Matcher m = Pattern.compile("(\\d+)\\s*([dhms])").matcher(s);
        double total = -1;
        while (m.find()) {
            double v = Double.parseDouble(m.group(1));
            double h = switch (m.group(2)) {
                case "d" -> v * 24;
                case "h" -> v;
                case "m" -> v / 60;
                default -> v / 3600;
            };
            total = Math.max(total, 0) + h;
        }
        return total;
    }

    private void finish() {
        if (step == Step.IDLE) return;
        step = Step.IDLE;
        queue.clear();
        List<String> report = new ArrayList<>();
        for (Result r : results) {
            List<String> reasons = new ArrayList<>();
            if (r.broken >= 0 && r.playtimeHours >= number("minPlaytimeHours")
                    && r.broken <= number("maxBlocksBroken")) {
                reasons.add(Math.round(r.playtimeHours) + "h played, " + Math.round(r.broken) + " broken");
            }
            if (r.money >= 0 && r.money <= number("maxMoney")) reasons.add("money " + Math.round(r.money));
            r.alts.forEach((alt, percent) -> {
                if (percent >= number("minAltPercent") && scanned.contains(alt.toLowerCase(Locale.ROOT))) {
                    reasons.add("alt " + alt + " " + percent + "% (also here)");
                }
            });
            if (reasons.size() >= 2) report.add(r.name + ": " + String.join(" | ", reasons));
        }
        say("Done. Checked " + results.size() + ", to review: " + report.size());
        report.forEach(this::say);
        try {
            Files.write(FabricLoader.getInstance().getGameDir().resolve("altcheck-report.txt"), report);
        } catch (IOException e) {
            say("Could not save report: " + e.getMessage());
        }
    }

    private void say(String text) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.displayClientMessage(Component.literal("[AltCheck] " + text), false);
    }

    private Double number(String key) {
        return Double.parseDouble(cfg.getProperty(key).trim());
    }

    private void loadConfig() {
        cfg.setProperty("minPlaytimeHours", "5");
        cfg.setProperty("maxBlocksBroken", "500");
        cfg.setProperty("maxMoney", "100000");
        cfg.setProperty("minAltPercent", "90");
        cfg.setProperty("delayTicks", "40");
        Path file = FabricLoader.getInstance().getConfigDir().resolve("altcheck.properties");
        try {
            if (Files.exists(file)) {
                try (Reader in = Files.newBufferedReader(file)) { cfg.load(in); }
            } else {
                try (Writer out = Files.newBufferedWriter(file)) { cfg.store(out, "AltCheck limits"); }
            }
        } catch (IOException e) {
            System.err.println("[AltCheck] config: " + e.getMessage());
        }
    }
}
