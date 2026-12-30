package de.threelives;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.UserBanListEntry;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.LivingEntity;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class ThreeLivesMod implements ModInitializer {
    private static final int MAX_LIVES = 3;
    private static final long HIT_MILLIS = 10_000L;
    private static final long MAX_COMBAT_MILLIS = 240_000L;
    private static final String BAN_REASON = "Alle 3 Leben verbraucht!";

    /** Combat-Zustand: Ende des Timers und letzter Gegner. */
    private record Combat(long until, UUID opponent, String opponentName) {}

    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("three_lives.json");
    private final Map<UUID, Integer> lives = new HashMap<>();
    private final Map<UUID, Combat> combat = new HashMap<>();
    private final List<UUID> pendingKicks = new ArrayList<>();
    private boolean stopping;
    private int ticks;

    @Override
    public void onInitialize() {
        load();

        ServerLifecycleEvents.SERVER_STARTED.register(server -> stopping = false);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> stopping = true);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> onJoin(handler.getPlayer()));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> onDisconnect(handler.getPlayer()));
        ServerLivingEntityEvents.AFTER_DAMAGE.register(
                (entity, source, baseDamage, damage, blocked) -> onDamage(entity, source));
        ServerLivingEntityEvents.AFTER_DEATH.register(this::onDeath);
        ServerTickEvents.END_SERVER_TICK.register(this::onTick);
    }

    private void onJoin(ServerPlayer player) {
        Integer current = lives.get(player.getUUID());
        // Neu, oder mit 0 Leben wieder da (= per /pardon entbannt): 3 Leben
        if (current == null || current <= 0) {
            lives.put(player.getUUID(), MAX_LIVES);
            save();
        }
        showHearts(player);
    }

    /** Wird bei nicht-toedlichen Treffern aufgerufen (auch Projektile). */
    private void onDamage(LivingEntity entity, DamageSource source) {
        if (entity instanceof ServerPlayer victim
                && source.getEntity() instanceof ServerPlayer attacker
                && attacker != victim
                && !source.is(DamageTypes.THORNS)) {
            tag(victim, attacker);
            tag(attacker, victim);
        }
    }

    private void tag(ServerPlayer player, ServerPlayer opponent) {
        long now = System.currentTimeMillis();
        Combat old = combat.get(player.getUUID());
        long base = old == null ? now : Math.max(now, old.until());
        long until = Math.min(base + HIT_MILLIS, now + MAX_COMBAT_MILLIS);
        combat.put(player.getUUID(), new Combat(until, opponent.getUUID(), opponent.getScoreboardName()));
    }

    private void onDeath(LivingEntity entity, DamageSource source) {
        if (!(entity instanceof ServerPlayer victim)) {
            return;
        }
        Combat state = combat.remove(victim.getUUID());
        boolean inCombat = state != null && state.until() > System.currentTimeMillis();
        ServerPlayer killer = source.getEntity() instanceof ServerPlayer p && p != victim ? p : null;

        if (killer == null && !inCombat) {
            return; // Tod ohne Spieler und ohne Combat-Log: kein Lebensverlust
        }
        if (killer != null) {
            tag(killer, victim);
        }
        String winner = killer != null ? killer.getScoreboardName() : state.opponentName();
        loseLife(victim, winner);
    }

    private void loseLife(ServerPlayer victim, String winner) {
        MinecraftServer server = victim.level().getServer();
        UUID id = victim.getUUID();
        int left = Math.max(0, lives.getOrDefault(id, MAX_LIVES) - 1);
        lives.put(id, left);
        save();

        server.getPlayerList().broadcastSystemMessage(Component.literal(
                victim.getScoreboardName() + " wurde im Kampf von " + winner + " besiegt"), false);
        showHearts(victim);

        if (left == 0) {
            server.getPlayerList().getBans().add(new UserBanListEntry(
                    victim.nameAndId(), new Date(), "Three Lives", null, BAN_REASON));
            pendingKicks.add(id); // Kick erst am Tick-Ende, nicht mitten im Schadensereignis
        }
    }

    private void onDisconnect(ServerPlayer player) {
        Combat state = combat.get(player.getUUID());
        if (!stopping && state != null && state.until() > System.currentTimeMillis() && player.isAlive()) {
            // Combat-Logout: Spieler stirbt, onDeath zieht das Leben ab
            player.setHealth(0.0F);
            player.die(player.damageSources().genericKill());
        }
        combat.remove(player.getUUID());
    }

    private void onTick(MinecraftServer server) {
        if (!pendingKicks.isEmpty()) {
            List<UUID> kicks = List.copyOf(pendingKicks);
            pendingKicks.clear();
            for (UUID id : kicks) {
                ServerPlayer player = server.getPlayerList().getPlayer(id);
                if (player != null) {
                    player.connection.disconnect(Component.literal(BAN_REASON));
                }
            }
        }

        // Alle 0,5 Sekunden, damit die Actionbar nicht ausblendet
        if (++ticks % 10 == 0) {
            long now = System.currentTimeMillis();
            combat.values().removeIf(c -> c.until() <= now);
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                showHearts(player);
            }
        }
    }

    private void showHearts(ServerPlayer player) {
        int count = lives.getOrDefault(player.getUUID(), MAX_LIVES);
        MutableComponent text = Component.empty();
        for (int i = 0; i < MAX_LIVES; i++) {
            if (i > 0) {
                text.append(" ");
            }
            text.append(i < count
                    ? Component.literal("\u2764").withStyle(ChatFormatting.RED)
                    : Component.literal("\uD83D\uDDA4").withStyle(ChatFormatting.DARK_GRAY));
        }
        player.sendOverlayMessage(text);
    }

    private void load() {
        if (!Files.exists(file)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Map<UUID, Integer> data = gson.fromJson(reader, new TypeToken<Map<UUID, Integer>>() {}.getType());
            if (data != null) {
                lives.putAll(data);
            }
        } catch (IOException e) {
            // Lieber nicht starten, als die gespeicherten Leben zu ueberschreiben
            throw new UncheckedIOException("Konnte three_lives.json nicht lesen", e);
        }
    }

    private void save() {
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling("three_lives.json.tmp");
            Files.writeString(temp, gson.toJson(lives), StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.println("[Three Lives] Speichern fehlgeschlagen: " + e.getMessage());
        }
    }
}
