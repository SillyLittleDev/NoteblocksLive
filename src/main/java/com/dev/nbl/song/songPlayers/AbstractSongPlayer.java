package com.dev.nbl.song.songPlayers;

import com.google.common.collect.Queues;
import com.dev.nbl.NoteblocksLive;
import com.dev.nbl.render.RenderManager;
import com.dev.nbl.render.RenderedSong;
import com.dev.nbl.util.PreciseNotes;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.sound.Sound;
import com.github.retrooper.packetevents.protocol.sound.SoundCategory;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntitySoundEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSoundEffect;
import io.netty.channel.Channel;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

public abstract class AbstractSongPlayer {
    public static boolean defaultNowPlaying = false;
    public static Component nowPlayingPrefix;
    public static Component nowPlayingSuffix;

    protected Iterator<PreciseNotes.PacketPreciseNote> song;
    protected ScheduledTask songTask;
    protected ScheduledTask nowPlayingTask;
    protected String songName;
    protected int loop = 0;
    protected float volume = 1;
    protected float speed = 1;
    protected float playbackSpeed = 1;
    protected boolean nowPlayingMessage = defaultNowPlaying;

    private static final long PRE_QUEUE_NOTE_TIME = TimeUnit.MILLISECONDS.toNanos(100);
    private static final long MIN_REFILL_DELAY_NS = TimeUnit.MILLISECONDS.toNanos(10);
    private static final int MAX_NOTE_QUEUE = 2048; // Per PRE_QUEUE_NOTE_TIME
    // Notes dispatched later than this are dropped instead of being played in a burst.
    private static final long LATE_DROP_NS = TimeUnit.MILLISECONDS.toNanos(150);

    private ArrayList<TimedNoteGroup> noteGroups;
    private int nextGroupToQueue;
    private long songStartNs;
    private long playbackGeneration;
    private boolean paused;

    private final Queue<ScheduledTask> queuedNoteTasks = new ConcurrentLinkedQueue<>();
    private final Queue<String> queue = Queues.newConcurrentLinkedQueue();

    // Segment playback state. renderedSong is only set when its grouping matches noteGroups (speed 1, no rebuild).
    private RenderedSong renderedSong;
    private long songSession;
    private boolean naturalEnd;

    // Preparation phase: the song waits for its render and listeners' packs before the first note.
    private static final long PREPARE_POLL_MS = 250;
    private ScheduledTask prepareTask;
    private boolean preparing;
    private boolean renderSettled;
    private long prepareDeadlineNs;
    private int preparePolls;
    private final Set<UUID> loadingShownTo = ConcurrentHashMap.newKeySet();
    private static final long ASK_AFTER_NS = TimeUnit.MILLISECONDS.toNanos(1500);
    private static final Map<String, AbstractSongPlayer> PREPARING = new ConcurrentHashMap<>();

    // Who started the current song (gets the "still loading" hint). Null for console / automatic starts.
    private UUID requester;
    private long prepareStartNs;
    private boolean skipWaitingForOthers;
    private boolean askSent;
    private long starterReadySinceNs;
    private String prepareToken;
    private final Map<Object, ListenerState> listenerStates = new ConcurrentHashMap<>();
    private final ArrayList<Target> targetBuffer = new ArrayList<>();

    /*
     * A single receiver of the song: a player plus where the sound is emitted from (an entity or a position).
     * key identifies the receiver/emitter pair for segment tracking.
     */
    protected record Target(Object key, UUID player, User user, int entityId, Vector3d position) {
        public static Target entity(UUID player, User user, int entityId) {
            return new Target(player, player, user, entityId, null);
        }

        public static Target positioned(Object key, UUID player, User user, Vector3d position) {
            return new Target(key, player, user, -1, position);
        }
    }

    private static final class ListenerState {
        int segment = -1;
        List<String> currentKeys = List.of();
        List<String> previousKeys = List.of();
    }

    /*
     * Used to force a song player to stop playing.
     */
    abstract public void stopSong();
    abstract public void startSong(ArrayList<PreciseNotes.PacketPreciseNote> song, String songName);
    public abstract void addPlayer(Player player);
    public abstract void removePlayer(Player player);
    public abstract void removePlayer(UUID player);
    protected abstract void sendAudienceMessage(Component message);

    /*
     * Adds everyone who should currently hear the song.
     */
    protected abstract void collectTargets(List<Target> out);

    /*
     * The player who starts the next song; they are always waited for and get the "still loading" hint.
     */
    public synchronized void setRequester(org.bukkit.command.CommandSender sender) {
        requester = sender instanceof Player player ? player.getUniqueId() : null;
    }

    /*
     * Used by the [Start now] button: stop waiting for other listeners.
     */
    public static boolean startNow(String token, org.bukkit.command.CommandSender sender) {
        AbstractSongPlayer player = PREPARING.get(token);
        if (player == null) return false;

        synchronized (player) {
            if (!player.preparing) return false;
            player.skipWaitingForOthers = true;
        }

        return true;
    }

    /*
     * Stops whatever this song player is playing for one listener (e.g. they started their own song).
     */
    public synchronized void silenceFor(UUID player) {
        Set<String> keys = new HashSet<>();

        listenerStates.entrySet().removeIf(entry -> {
            boolean match = entry.getKey().equals(player)
                    || (entry.getKey() instanceof List<?> list && !list.isEmpty() && player.equals(list.getFirst()));
            if (match) {
                keys.addAll(entry.getValue().currentKeys);
                keys.addAll(entry.getValue().previousKeys);
            }
            return match;
        });

        Player online = Bukkit.getPlayer(player);
        if (online == null) return;

        loadingShownTo.remove(player);
        online.getScheduler().run(NoteblocksLive.getInstance(), _ -> {
            for (String key : keys) online.stopSound(key, org.bukkit.SoundCategory.RECORDS);
            online.clearTitle();
        }, null);
    }

    public void startSong(String name) {
        startSong(NoteblocksLive.getSongManager().getMusicSheet(name), name);
    }

    public synchronized void pauseSong() {
        if (paused || noteGroups == null) return;

        paused = true;
        playbackGeneration++;
        cancelPlaybackTasks();
        stopSegmentSounds();
    }

    public synchronized void resumeSong() {
        if (!paused) return;

        paused = false;
        for (ListenerState state : listenerStates.values()) state.segment = -1;

        if (preparing) {
            startPreparePolling();
            return;
        }

        if (nextGroupToQueue == noteGroups.size()) {
            finishPlayback(playbackGeneration);
            return;
        }

        songStartNs = System.nanoTime() - noteGroups.get(nextGroupToQueue).timeNs();

        if (speed != playbackSpeed) updateGroups();
        else queueLookahead(playbackGeneration);
    }

    public synchronized boolean isPaused() {
        return paused;
    }

    protected synchronized void stopPlaybackOnly() {
        playbackGeneration++;
        songSession++;
        cancelScheduledTasks();

        // When a song ends by itself the last segment is left to ring out, like live notes.
        if (!naturalEnd) stopSegmentSounds();
        listenerStates.clear();
        renderedSong = null;
        preparing = false;
        if (prepareToken != null) PREPARING.remove(prepareToken);
        clearLoading();

        clearPlaybackState();
    }

    protected synchronized void startPlayback(ArrayList<PreciseNotes.PacketPreciseNote> notes) {
        playbackGeneration++;
        cancelScheduledTasks();

        song = notes.iterator();
        noteGroups = buildNoteGroups(notes);
        nextGroupToQueue = 0;
        songStartNs = System.nanoTime();
        playbackSpeed = speed;
        paused = false;
        renderedSong = null;
        listenerStates.clear();
        long session = ++songSession;

        if (noteGroups.isEmpty()) {
            clearPlaybackState();
            endSong();
            return;
        }

        if (!beginPreparing(notes, session)) queueLookahead(playbackGeneration);

        if (nowPlayingMessage) {
            Component nowPlayingMessage = nowPlayingPrefix
                    .append(Component.text(songName, NamedTextColor.WHITE))
                    .append(nowPlayingSuffix);

            nowPlayingTask = Bukkit.getAsyncScheduler().runAtFixedRate(
                    NoteblocksLive.getInstance(),
                    _ -> {
                        if (!isPaused()) sendAudienceMessage(nowPlayingMessage);
                    },
                    10,
                    1000,
                    TimeUnit.MILLISECONDS
            );
        }
    }

    private synchronized void queueLookahead(long generation) {
        if (generation != playbackGeneration || noteGroups == null || paused) return;

        long nowNs = System.nanoTime();
        long queueUntilNs = safeAdd(nowNs, PRE_QUEUE_NOTE_TIME);
        int queuedThisRefill = 0;

        while (nextGroupToQueue < noteGroups.size()) {
            TimedNoteGroup group = noteGroups.get(nextGroupToQueue);
            long groupTargetNs = safeAdd(songStartNs, group.timeNs());

            if (groupTargetNs > queueUntilNs) break;

            queueGroup(generation, group, groupTargetNs);
            nextGroupToQueue++;

            if (++queuedThisRefill >= MAX_NOTE_QUEUE) break;
        }

        if (nextGroupToQueue < noteGroups.size()) {
            TimedNoteGroup nextGroup = noteGroups.get(nextGroupToQueue);
            long nextGroupTargetNs = safeAdd(songStartNs, nextGroup.timeNs());
            long refillTargetNs = nextGroupTargetNs - PRE_QUEUE_NOTE_TIME;
            long delayNs = Math.max(MIN_REFILL_DELAY_NS, refillTargetNs - System.nanoTime());

            Plugin plugin = NoteblocksLive.getInstance();

            songTask = Bukkit.getAsyncScheduler().runDelayed(
                    plugin,
                    _ -> queueLookahead(generation),
                    delayNs,
                    TimeUnit.NANOSECONDS
            );
        } else {
            songTask = null;
        }
    }

    private void queueGroup(long generation, TimedNoteGroup group, long targetNs) {
        long delayNs = Math.max(0L, targetNs - System.nanoTime());
        Plugin plugin = NoteblocksLive.getInstance();

        if (delayNs == 0L) {
            Bukkit.getAsyncScheduler().runNow(
                    plugin,
                    _ -> playQueuedGroup(generation, group, targetNs)
            );
            return;
        }

        ScheduledTask task = Bukkit.getAsyncScheduler().runDelayed(
                plugin,
                scheduledTask -> {
                    queuedNoteTasks.remove(scheduledTask);
                    playQueuedGroup(generation, group, targetNs);
                },
                delayNs,
                TimeUnit.NANOSECONDS
        );

        queuedNoteTasks.add(task);
    }

    private synchronized void playQueuedGroup(long generation, TimedNoteGroup group, long targetNs) {
        if (generation != playbackGeneration || noteGroups == null || paused) return;
        boolean finalGroup = group.index() == noteGroups.size() - 1;

        dispatchGroup(group, System.nanoTime() - targetNs > LATE_DROP_NS);

        if (finalGroup) finishPlayback(generation);
    }

    private void dispatchGroup(TimedNoteGroup group, boolean late) {
        targetBuffer.clear();
        collectTargets(targetBuffer);

        RenderManager renderManager = RenderManager.get();
        RenderedSong rendered = renderManager != null && renderManager.isForceLive() ? null : renderedSong;
        int segment = rendered == null ? -1 : rendered.segmentOfGroup(group.index());
        boolean segmentStart = rendered != null && rendered.isSegmentStart(group.index());

        for (Target target : targetBuffer) {
            User user = target.user();
            if (user == null) continue;

            // Do not pile packets onto a connection that is already backed up, or onto a client that is applying a
            // pack (it stalls, then plays everything queued at once); both would only produce a burst of notes.
            boolean backedUp = (user.getChannel() instanceof Channel channel && !channel.isWritable())
                    || (renderManager != null && renderManager.isClientBusy(target.player()));
            boolean wrote = false;

            ListenerState state = null;

            if (rendered != null) {
                state = listenerStates.computeIfAbsent(target.key(), _ -> new ListenerState());

                if (segmentStart) {
                    if (!late && !backedUp && renderManager.isReady(target.player(), rendered)) {
                        // All stems of the segment go out in the same flush so the client starts them together.
                        for (int stem = 0; stem < rendered.stems(); stem++)
                            user.writePacket(soundPacket(target, rendered.sound(segment, stem), volume, 1f));
                        wrote = true;
                        state.segment = segment;
                        state.previousKeys = state.currentKeys;
                        state.currentKeys = rendered.soundKeys(segment);
                    } else {
                        state.segment = -1;
                        renderManager.requestDelivery(target.player(), rendered);
                    }
                }
            }

            boolean coveredBySegment = state != null && state.segment == segment && segment >= 0;

            if (!coveredBySegment && !late && !backedUp) {
                for (PreciseNotes.PacketPreciseNote note : group.notes()) {
                    user.writePacket(soundPacket(target, note.sound(), (float) note.volume() * volume, note.pitch()));
                    wrote = true;
                }
            }

            if (wrote) user.flushPackets();
        }
    }

    private static PacketWrapper<?> soundPacket(Target target, Sound sound, float volume, float pitch) {
        if (target.position() != null)
            return new WrapperPlayServerSoundEffect(sound, SoundCategory.RECORD, target.position(), volume, pitch);

        return new WrapperPlayServerEntitySoundEffect(sound, SoundCategory.RECORD, target.entityId(), volume, pitch);
    }

    /*
     * Starts rendering the song and holds playback until listeners have its audio (or the wait times out).
     * Returns false if the song should start right away with live notes.
     */
    private boolean beginPreparing(ArrayList<PreciseNotes.PacketPreciseNote> notes, long session) {
        RenderManager renderManager = RenderManager.get();
        if (renderManager == null || !renderManager.isEnabled() || renderManager.isForceLive() || speed != 1f) return false;

        int groupCount = noteGroups.size();

        preparing = true;
        renderSettled = false;
        preparePolls = 0;
        prepareStartNs = System.nanoTime();
        prepareDeadlineNs = prepareStartNs + renderManager.maxWaitNs();
        skipWaitingForOthers = false;
        askSent = false;
        starterReadySinceNs = 0;

        if (prepareToken != null) PREPARING.remove(prepareToken);
        prepareToken = Long.toString(System.nanoTime() & 0xFFFFFFFFL, 36) + Integer.toString(System.identityHashCode(this), 36);
        PREPARING.put(prepareToken, this);

        renderManager.prepare(notes).whenComplete((rendered, error) -> {
            synchronized (this) {
                if (session != songSession) return;

                if (rendered != null && noteGroups != null && speed == 1f && playbackSpeed == 1f
                        && rendered.groupCount() == groupCount && noteGroups.size() == groupCount) {
                    renderedSong = rendered;
                }

                renderSettled = true;
            }
        });

        startPreparePolling();
        return true;
    }

    private void startPreparePolling() {
        if (prepareTask != null) prepareTask.cancel();

        long generation = playbackGeneration;

        prepareTask = Bukkit.getAsyncScheduler().runAtFixedRate(
                NoteblocksLive.getInstance(),
                task -> {
                    if (!pollPreparing(generation)) task.cancel();
                },
                0,
                PREPARE_POLL_MS,
                TimeUnit.MILLISECONDS
        );
    }

    /*
     * Returns false once polling should stop.
     */
    private synchronized boolean pollPreparing(long generation) {
        if (generation != playbackGeneration || !preparing || paused || noteGroups == null) return false;

        preparePolls++;
        boolean timedOut = System.nanoTime() > prepareDeadlineNs;

        targetBuffer.clear();
        collectTargets(targetBuffer);

        boolean waiting = !renderSettled;
        List<String> pendingOthers = new ArrayList<>();
        boolean starterPending = false;
        RenderManager renderManager = RenderManager.get();
        RenderManager.WaitMode mode = renderManager.waitMode();
        UUID starter = requester;

        if (renderSettled && renderedSong != null) {
            for (Target target : targetBuffer) {
                RenderManager.Delivery delivery = renderManager.delivery(target.player(), renderedSong);

                if (delivery == RenderManager.Delivery.NOT_REQUESTED) {
                    renderManager.requestDelivery(target.player(), renderedSong);
                    delivery = RenderManager.Delivery.PENDING;
                }

                if (delivery != RenderManager.Delivery.PENDING) continue;

                if (target.player().equals(starter)) {
                    starterPending = true;
                } else {
                    Player other = Bukkit.getPlayer(target.player());
                    String name = other != null ? other.getName() : target.player().toString();
                    if (!pendingOthers.contains(name)) pendingOthers.add(name);
                }
            }
        }

        // Without a player who started it there is nobody to ask, so wait like ALWAYS.
        boolean waitForOthers = !skipWaitingForOthers && (mode == RenderManager.WaitMode.ALWAYS
                || (mode == RenderManager.WaitMode.ASK));

        if (!pendingOthers.isEmpty() && waitForOthers) waiting = true;

        // Location based players fill their audience a tick after starting, so always poll at least twice.
        if (preparePolls < 2) waiting = true;

        if (starterPending) waiting = true;

        // Ask once the starter's own audio is ready (so they are in game to see it) and others are still loading.
        if (renderSettled && !starterPending && starterReadySinceNs == 0) starterReadySinceNs = System.nanoTime();

        if (waiting && !timedOut) {
            if (mode == RenderManager.WaitMode.ASK && !askSent && !pendingOthers.isEmpty() && starter != null
                    && starterReadySinceNs != 0 && System.nanoTime() - starterReadySinceNs > ASK_AFTER_NS) {
                askSent = true;
                askStarter(starter, pendingOthers);
            }

            showLoading(targetBuffer, pendingOthers.size());
            return true;
        }

        preparing = false;
        prepareTask = null;
        if (prepareToken != null) PREPARING.remove(prepareToken);
        clearLoading();

        songStartNs = System.nanoTime();
        queueLookahead(playbackGeneration);
        return false;
    }

    private void showLoading(List<Target> targets, int waitingOn) {
        Component subtitle = waitingOn == 0
                ? Component.empty()
                : Component.text("Waiting for " + waitingOn + (waitingOn == 1 ? " player" : " players") + " to load", NamedTextColor.GRAY);

        Title title = Title.title(
                Component.text(RenderManager.LOADING_TEXT, NamedTextColor.LIGHT_PURPLE),
                subtitle,
                Title.Times.times(java.time.Duration.ZERO, java.time.Duration.ofMillis(1500), java.time.Duration.ofMillis(300))
        );

        Plugin plugin = NoteblocksLive.getInstance();

        for (Target target : targets) {
            Player player = Bukkit.getPlayer(target.player());
            if (player == null) continue;

            loadingShownTo.add(target.player());
            player.getScheduler().run(plugin, _ -> player.showTitle(title), null);
        }
    }

    private void askStarter(UUID starter, List<String> pending) {
        Player player = Bukkit.getPlayer(starter);
        if (player == null) return;

        long secondsLeft = Math.max(0, (prepareDeadlineNs - System.nanoTime()) / 1_000_000_000L);

        Component message = Component.text("\u266B ", NamedTextColor.LIGHT_PURPLE)
                .append(Component.text("Other players are still loading this song ", NamedTextColor.GRAY))
                .append(Component.text("(" + String.join(", ", pending) + ")", NamedTextColor.WHITE))
                .append(Component.text(". Don't want to wait? ", NamedTextColor.GRAY))
                .append(Component.text("[Click here]", NamedTextColor.GREEN, net.kyori.adventure.text.format.TextDecoration.BOLD)
                        .clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/songs controls start-now " + prepareToken))
                        .hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(
                                Component.text("Start now. Players still loading hear live notes until their audio arrives."))))
                .append(Component.text(" (starts by itself in " + secondsLeft + "s)", NamedTextColor.DARK_GRAY));

        player.getScheduler().run(NoteblocksLive.getInstance(), _ -> player.sendMessage(message), null);
    }

    private void clearLoading() {
        Plugin plugin = NoteblocksLive.getInstance();

        for (UUID uuid : loadingShownTo) {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) player.getScheduler().run(plugin, _ -> player.clearTitle(), null);
        }

        loadingShownTo.clear();
    }

    private void stopSegmentSounds() {
        if (listenerStates.isEmpty()) return;

        Map<UUID, Set<String>> toStop = new HashMap<>();

        targetBuffer.clear();
        collectTargets(targetBuffer);
        Map<Object, UUID> owners = new HashMap<>();
        for (Target target : targetBuffer) owners.put(target.key(), target.player());

        for (Map.Entry<Object, ListenerState> entry : listenerStates.entrySet()) {
            ListenerState state = entry.getValue();
            UUID player = owners.getOrDefault(entry.getKey(), entry.getKey() instanceof UUID uuid ? uuid : null);

            if (player != null) {
                Set<String> keys = toStop.computeIfAbsent(player, _ -> new HashSet<>());
                keys.addAll(state.currentKeys);
                keys.addAll(state.previousKeys);
            }

            state.segment = -1;
            state.currentKeys = List.of();
            state.previousKeys = List.of();
        }

        Plugin plugin = NoteblocksLive.getInstance();

        toStop.forEach((uuid, keys) -> {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null || keys.isEmpty()) return;

            player.getScheduler().run(plugin, _ -> {
                for (String key : keys) player.stopSound(key, org.bukkit.SoundCategory.RECORDS);
            }, null);
        });
    }

    private void finishPlayback(long generation) {
        boolean shouldEnd;

        synchronized (this) {
            shouldEnd = generation == playbackGeneration && noteGroups != null;

            if (!shouldEnd) return;

            cancelScheduledTasks();
            clearPlaybackState();
            naturalEnd = true;
        }

        try {
            endSong();
        } finally {
            synchronized (this) {
                naturalEnd = false;
            }
        }
    }

    private void cancelScheduledTasks() {
        cancelPlaybackTasks();

        if (nowPlayingTask != null) {
            nowPlayingTask.cancel();
            nowPlayingTask = null;
        }
    }

    private void cancelPlaybackTasks() {
        if (prepareTask != null) {
            prepareTask.cancel();
            prepareTask = null;
        }

        if (songTask != null) {
            songTask.cancel();
            songTask = null;
        }

        ScheduledTask queuedTask;
        while ((queuedTask = queuedNoteTasks.poll()) != null) queuedTask.cancel();
    }

    private void clearPlaybackState() {
        song = null;
        noteGroups = null;
        nextGroupToQueue = 0;
        songStartNs = 0L;
        paused = false;
    }

    private ArrayList<TimedNoteGroup> buildNoteGroups(ArrayList<PreciseNotes.PacketPreciseNote> notes) {
        ArrayList<TimedNoteGroup> groups = new ArrayList<>();

        if (notes == null || notes.isEmpty()) return groups;

        long currentTimeNs = 0L;
        long groupTimeNs = 0L;
        ArrayList<PreciseNotes.PacketPreciseNote> currentGroup = new ArrayList<>();

        for (PreciseNotes.PacketPreciseNote note : notes) {
            if (currentGroup.isEmpty()) groupTimeNs = currentTimeNs;

            currentGroup.add(note);

            long pause = Math.max(0L, note.postPause());
            currentTimeNs = safeAdd(currentTimeNs, pause);

            if (pause > 0L) {
                groups.add(new TimedNoteGroup(
                        (long) (groupTimeNs / speed),
                        List.copyOf(currentGroup),
                        groups.size()
                ));

                currentGroup.clear();
            }
        }

        if (!currentGroup.isEmpty()) {
            groups.add(new TimedNoteGroup(
                    (long) (groupTimeNs / speed),
                    List.copyOf(currentGroup),
                    groups.size()
            ));
        }

        return groups;
    }

    protected synchronized void updateGroups() {
        if (paused || noteGroups == null || noteGroups.isEmpty() || speed <= 0) return;

        if (preparing) {
            // Not started yet: drop the render and start with live notes at the new speed.
            preparing = false;
            renderedSong = null;
            clearLoading();
            playbackGeneration++;
            cancelPlaybackTasks();

            ArrayList<TimedNoteGroup> rescaled = new ArrayList<>();
            for (TimedNoteGroup group : noteGroups)
                rescaled.add(new TimedNoteGroup((long) (group.timeNs() * playbackSpeed / speed), group.notes(), group.index()));

            noteGroups = rescaled;
            playbackSpeed = speed;
            songStartNs = System.nanoTime();
            queueLookahead(playbackGeneration);
            return;
        }

        long nowNs = System.nanoTime();
        long elapsedNs = Math.max(0L, nowNs - songStartNs);

        ArrayList<TimedNoteGroup> remaining = new ArrayList<>();

        for (TimedNoteGroup group : noteGroups) {
            long remainingNs = group.timeNs() - elapsedNs;

            if (remainingNs <= 0) continue;

            long newTimeNs = (long) (remainingNs * playbackSpeed / speed);

            remaining.add(new TimedNoteGroup(newTimeNs, group.notes(), remaining.size()));
        }

        playbackGeneration++;
        cancelPlaybackTasks();

        if (renderedSong != null) {
            stopSegmentSounds();
            renderedSong = null;
        }

        noteGroups = remaining;
        nextGroupToQueue = 0;
        songStartNs = nowNs;
        playbackSpeed = speed;

        if (noteGroups.isEmpty()) {
            clearPlaybackState();
            endSong();
            return;
        }

        queueLookahead(playbackGeneration);
    }

    private static long safeAdd(long left, long right) {
        long result = left + right;

        if (((left ^ result) & (right ^ result)) < 0) {
            return right >= 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
        }

        return result;
    }

    /*
     * Used to end a song. This can either be done automatically when a song completes, or manually to skip.
     */
    public void endSong() {
        if (loop != 0 && songName != null) {
            if (loop != -1) loop--;
            startSong(songName);
            return;
        }

        if (!queue.isEmpty()) startSong(queue.poll());
        else stopSong();
    }

    public void addToQueue(String songName) {
        queue.add(songName);
    }

    public Queue<String> getQueue() {
        return queue;
    }

    public void setLoops(int loop) {
        this.loop = loop;
    }

    public int getLoops() {
        return loop;
    }

    public void setVolume(float volume) {
        setVolume(volume, false);
    }

    public void setVolume(float volume, boolean updateRange) {
        this.volume = volume;

        if (updateRange) updateVolume();
    }

    protected void updateVolume() {}

    public float getVolume() {
        return volume;
    }

    public void setSpeed(float speed) {
        this.speed = speed;

        updateGroups();
    }

    public float getSpeed() {
        return speed;
    }

    public String getSongName() {
        return songName;
    }

    public boolean toggleNowPlaying() {
        nowPlayingMessage = !nowPlayingMessage;
        return nowPlayingMessage;
    }

    public void setNowPlaying(boolean nowPlayingMessage, boolean stopCurrentTask) {
        this.nowPlayingMessage = nowPlayingMessage;

        if (!stopCurrentTask || nowPlayingTask == null) return;

        nowPlayingTask.cancel();
        nowPlayingTask = null;
    }

    public boolean nowPlayingMessage() {
        return nowPlayingMessage;
    }

    private record TimedNoteGroup(long timeNs, List<PreciseNotes.PacketPreciseNote> notes, int index) {}
}
