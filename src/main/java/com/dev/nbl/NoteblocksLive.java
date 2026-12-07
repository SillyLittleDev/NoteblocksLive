package com.dev.nbl;

import com.dev.nbl.listeners.RenameListener;
import com.dev.nbl.render.RenderManager;
import com.dev.nbl.song.songPlayers.*;
import com.github.retrooper.packetevents.PacketEvents;
import com.dev.nbl.commands.SongCommand;
import com.dev.nbl.listeners.EveryPlayerListener;
import com.dev.nbl.listeners.PlayerLeaveJoinListener;
import com.dev.nbl.listeners.ResourcePackListener;
import com.dev.nbl.song.SongManager;
import com.dev.nbl.util.CustomInstrumentRegistry;
import com.dev.nbl.util.MidiFileConverter;
import com.dev.nbl.util.NBSFileConverter;
import com.dev.nbl.util.PreciseNotes;
import com.dev.nbl.util.SoundKeyResolver;
import io.github.retrooper.packetevents.factory.spigot.SpigotPacketEventsBuilder;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.logging.Level;

public final class NoteblocksLive extends JavaPlugin {
    private static NoteblocksLive musicManager;
    private SongManager songManager;

    private final HashMap<Player, IndividualSongPlayer> songPlayers = new HashMap<>();
    private final HashMap<String, AbstractSongPlayer> otherPlayers = new HashMap<>(); // For location and follow players

    private boolean packetEventsLoaded;
    public boolean enableCustomSounds = true;
    public boolean enableDefaultResourcePack = true;
    public boolean requireResourcePack = true;
    public boolean normalizeSongVolume = true;

    private ResourcePackListener resourcePackListener;
    private RenderManager renderManager;

    @Override
    public void onLoad() {
        try {
            PacketEvents.setAPI(SpigotPacketEventsBuilder.build(this));
            PacketEvents.getAPI().load();

            packetEventsLoaded = true;
        } catch (Throwable throwable) {
            getLogger().log(Level.SEVERE, "PacketEvents failed during onLoad", throwable);
        }
    }

    @Override
    public void onEnable() {
        if (!packetEventsLoaded) {
            getLogger().severe("PacketEvents failed to load, disabling MCMidi.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        saveDefaultConfig();

        PacketEvents.getAPI().init();
        musicManager = this;
        songManager = new SongManager();

        PlayerLeaveJoinListener playerLeaveJoinListener = new PlayerLeaveJoinListener(this);
        RenameListener renameListener = new RenameListener(songManager);
        renderManager = new RenderManager(this);
        resourcePackListener = new ResourcePackListener(this, renderManager);

        PluginManager pm = Bukkit.getPluginManager();

        pm.registerEvents(playerLeaveJoinListener, this);
        pm.registerEvents(new EveryPlayerListener(this), this);
        pm.registerEvents(resourcePackListener, this);
        pm.registerEvents(renameListener, this);
        pm.registerEvents(renderManager, this);

        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            Commands commands = event.registrar();

            new SongCommand(songManager, this, playerLeaveJoinListener, renameListener).register(commands);
        });

        saveResource("pack-26.2.zip", false);

        renderManager.start();
        reload();
    }

    @Override
    public void onDisable() {
        if (renderManager != null) renderManager.stop();
        PacketEvents.getAPI().terminate();
    }

    public void reload() {
        reloadConfig();
        CustomInstrumentRegistry customInstrumentRegistry = CustomInstrumentRegistry.load(this);

        SoundKeyResolver.setCustomInstrumentRegistry(customInstrumentRegistry);
        MidiFileConverter.setCustomInstrumentRegistry(customInstrumentRegistry);
        NBSFileConverter.setCustomInstrumentRegistry(customInstrumentRegistry);

        songManager.load();

        enableCustomSounds = getConfig().getBoolean("enable-custom-sounds", true);
        enableDefaultResourcePack = getConfig().getBoolean("use-default-pack-download", true);
        requireResourcePack = getConfig().getBoolean("require-resource-pack", true);
        normalizeSongVolume = getConfig().getBoolean("normalize-song-volume", true);

        AbstractSongPlayer.defaultNowPlaying = getConfig().getBoolean("default-now-playing", true);
        AbstractSongPlayer.nowPlayingPrefix = MiniMessage.miniMessage().deserialize(getConfig().getString("now-playing.prefix", "<light_purple>♫ </light_purple>"));
        AbstractSongPlayer.nowPlayingSuffix = MiniMessage.miniMessage().deserialize(getConfig().getString("now-playing.suffix", "<light_purple> ♫</light_purple>"));

        resourcePackListener.reloadPackRequest();
        renderManager.onSongsReloaded();
    }

    public HashMap<Player, IndividualSongPlayer> getSongPlayers() {
        return songPlayers;
    }

    public HashMap<String, AbstractSongPlayer> getOtherPlayers() {
        return otherPlayers;
    }

    public void addSongPlayer(AbstractSongPlayer songPlayer, String name) {
        if (getOtherPlayers().containsKey(name)) {
            AbstractSongPlayer sp = musicManager.getOtherPlayers().get(name);
            sp.stopSong();
            musicManager.getOtherPlayers().remove(name);
        }

        otherPlayers.put(name, songPlayer);
    }

    public void removeSongPlayer(String name) {
        otherPlayers.remove(name);
    }

    public void stopSongPlayer(String name) {
        if (!otherPlayers.containsKey(name)) return;

        AbstractSongPlayer sp = musicManager.getOtherPlayers().get(name);
        sp.stopSong();
        otherPlayers.remove(name);
    }

    public AbstractSongPlayer getOtherPlayer(String name) {
        return otherPlayers.get(name);
    }

    public IndividualSongPlayer getSongPlayer(Player player) {
        return songPlayers.get(player);
    }

    public void playSong(Player player, String song) {
        playSong(player, song, 0);
    }

    public void playSong(Player player, String song, int loop) {
        if (!songPlayers.containsKey(player)) songPlayers.put(player, new IndividualSongPlayer(player));

        leaveAllListening(player);

        IndividualSongPlayer sp = songPlayers.get(player);
        sp.setRequester(player);
        sp.startSong(song);
        sp.setLoops(loop);

        if (!sp.nowPlayingMessage()) player.sendActionBar(
                Component.text("Now Playing: ", NamedTextColor.WHITE)
                        .append(Component.text(song, NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD))
        );
    }

    public void stopSong(Player player) {
        if (!songPlayers.containsKey(player)) return;

        songPlayers.get(player).stopSong();
    }

    public void playSong(Player player, ArrayList<PreciseNotes.PacketPreciseNote> notes, String name) {
        playSong(player, notes, name, null);
    }

    public void playSong(Player player, ArrayList<PreciseNotes.PacketPreciseNote> notes, String name, org.bukkit.command.CommandSender requester) {
        if (!songPlayers.containsKey(player)) songPlayers.put(player, new IndividualSongPlayer(player));

        leaveAllListening(player);

        IndividualSongPlayer sp = songPlayers.get(player);
        sp.setRequester(requester != null ? requester : player);
        sp.startSong(notes, name);
    }

    /*
     * A player hears one personal song at a time: their own song replaces "play for all" for them.
     */
    public void leaveAllListening(Player player) {
        if (otherPlayers.get("All-Listening") instanceof AudienceSongPlayer asp) {
            asp.removePlayer(player);
            asp.silenceFor(player.getUniqueId());
        }
    }

    /*
     * "Play for all" replaces everyone's personal songs.
     */
    public void stopIndividualSongs() {
        for (IndividualSongPlayer sp : songPlayers.values()) sp.stopSong();
    }

    public void removePlayer(Player player) {
        songPlayers.remove(player);

        for (AbstractSongPlayer sp : songPlayers.values()) {
            if (sp instanceof AudienceSongPlayer asp) asp.removePlayer(player);
            else if (sp instanceof LocationSongPlayer lsp) lsp.removePlayer(player);
            else if (sp instanceof FollowSongPlayer fsp) fsp.removePlayer(player);
        }
    }

    public void addPlayer(Player player) {
        songPlayers.put(player, new IndividualSongPlayer(player));
    }

    public static SongManager getSongManager() {
        return getInstance().songManager;
    }

    public static NoteblocksLive getInstance() {
        return musicManager;
    }
}
