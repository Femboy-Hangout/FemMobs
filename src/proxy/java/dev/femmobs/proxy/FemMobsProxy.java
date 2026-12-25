package dev.femmobs.proxy;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;

/**
 * FemMobs on a Velocity proxy (listed in velocity-plugin.json): tells the servers how many players each server has
 * and which are in maintenance, for NPCs with a `server`. Sent over and over, because a message only travels through
 * a player's connection: one sent to an empty server is lost.
 */
public final class FemMobsProxy {

    private static final MinecraftChannelIdentifier CHANNEL = MinecraftChannelIdentifier.from(NetworkStatus.CHANNEL);

    private final ProxyServer proxy;
    private final Logger log;
    private boolean failing;

    @Inject
    public FemMobsProxy(ProxyServer proxy, Logger log) {
        this.proxy = proxy;
        this.log = log;
    }

    @Subscribe
    public void onStart(ProxyInitializeEvent event) {
        proxy.getChannelRegistrar().register(CHANNEL);
        proxy.getScheduler().buildTask(this, this::send).repeat(2, TimeUnit.SECONDS).schedule();
        log.info(proxy.getPluginManager().isLoaded("maintenance")
            ? "Sending player counts and maintenance to the servers' NPCs."
            : "Sending player counts to the servers' NPCs. The Maintenance plugin isn't installed, so they never show maintenance.");
    }

    /** Nothing on this channel may pass through the proxy, or a modified client could fake the status. */
    @Subscribe
    public void onMessage(PluginMessageEvent event) {
        if (event.getIdentifier().equals(CHANNEL)) event.setResult(PluginMessageEvent.ForwardResult.handled());
    }

    private void send() {
        Set<String> closed = new HashSet<>();
        boolean everything = false;
        try {
            everything = readMaintenance(closed);
            failing = false;
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (!failing) log.warn("Can't read the Maintenance plugin, so NPCs only show player counts: {}", e.toString());
            failing = true;
        }
        Map<String, NetworkStatus.Server> servers = new HashMap<>();
        for (RegisteredServer server : proxy.getAllServers()) {
            String name = server.getServerInfo().getName().toLowerCase(Locale.ROOT);
            servers.put(name, new NetworkStatus.Server(server.getPlayersConnected().size(), everything || closed.contains(name)));
        }
        byte[] data = new NetworkStatus(servers).write();
        for (RegisteredServer server : proxy.getAllServers()) {
            if (!server.getPlayersConnected().isEmpty()) server.sendPluginMessage(CHANNEL, data);
        }
    }

    /**
     * Fills [closed] with the servers in maintenance (lowercase); true when the whole network is. Asked by reflection
     * each time, so FemMobs doesn't need the Maintenance plugin and reloading it breaks nothing.
     */
    @SuppressWarnings("unchecked")
    private boolean readMaintenance(Set<String> closed) throws ReflectiveOperationException {
        Object plugin = proxy.getPluginManager().getPlugin("maintenance").flatMap(p -> p.getInstance()).orElse(null);
        if (plugin == null) return false;
        ClassLoader loader = plugin.getClass().getClassLoader();
        Object api = Class.forName("eu.kennytv.maintenance.api.MaintenanceProvider", true, loader).getMethod("get").invoke(null);
        if (api == null) throw new IllegalStateException("it isn't ready");
        Class<?> type = Class.forName("eu.kennytv.maintenance.api.proxy.MaintenanceProxy", true, loader);
        for (String name : (Collection<String>) type.getMethod("getMaintenanceServers").invoke(api)) closed.add(name.toLowerCase(Locale.ROOT));
        return (boolean) type.getMethod("isMaintenance").invoke(api);
    }
}
