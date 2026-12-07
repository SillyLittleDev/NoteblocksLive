package com.dev.nbl.listeners;

import com.dev.nbl.NoteblocksLive;
import com.dev.nbl.render.RenderManager;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import java.net.URI;
import java.util.UUID;

public class ResourcePackListener implements Listener {
    private static final UUID uuid = UUID.randomUUID();
    private final NoteblocksLive plugin;
    private final RenderManager renderManager;
    ResourcePackRequest pack;

    public ResourcePackListener(NoteblocksLive plugin, RenderManager renderManager) {
        this.plugin = plugin;
        this.renderManager = renderManager;
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        // Older clients can only hold one server pack; they get the legacy pack (base + rendered songs) instead.
        boolean sentLegacyPack = renderManager.handleJoin(event.getPlayer(), plugin.enableDefaultResourcePack);

        if (!plugin.enableDefaultResourcePack || sentLegacyPack) return;

        // Prefer the self-hosted copy of the default pack, which also carries the "Loading Music" texts.
        ResourcePackInfo selfHosted = renderManager.basePackInfo(event.getPlayer(), uuid);

        if (selfHosted != null) {
            Audience.audience(event.getPlayer()).sendResourcePacks(ResourcePackRequest.resourcePackRequest()
                    .replace(false)
                    .required(plugin.requireResourcePack)
                    .packs(selfHosted)
                    .prompt(pack.prompt())
                    .build());
            return;
        }

        Audience.audience(event.getPlayer()).sendResourcePacks(pack);
    }

    public void reloadPackRequest() {
        pack = ResourcePackRequest.resourcePackRequest().
                replace(false)
                .required(plugin.requireResourcePack)
                .packs(ResourcePackInfo.resourcePackInfo()
                        .id(uuid)
                        .uri(URI.create("https://github.com/SillyLittleDev/NoteblocksLive/releases/download/v1.0.0/pack-26.2.zip"))
                        .hash("6a51fdb8a9f1b25da85665033e0485db735c28bf")
                )
                .prompt(
                        Component.text("Would you like to enable the resource pack for MC Midi?", NamedTextColor.WHITE)
                                .append(Component.newline())
                                .append(Component.text("Warning: Not using this pack will likely make some custom music sound wrong.", NamedTextColor.RED))
                ) // test what this looks like
                .build();
    }
}
