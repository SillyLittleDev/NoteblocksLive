package com.dev.nbl.render;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.DefaultFileRegion;
import io.netty.util.AttributeKey;
import net.kyori.adventure.key.Key;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/*
 * Serves pack downloads on the Minecraft port itself. A handler placed first in every new connection looks at the
 * first bytes: HTTP requests are answered with the pack file, anything else is a normal Minecraft connection and the
 * handler removes itself (after noting the host/port the client connected with, used to build pack URLs).
 * This way every player who can join can also download packs, without extra ports or router forwarding.
 */
public final class GamePortHttp {
    public static final AttributeKey<String> CONNECT_HOST = AttributeKey.valueOf("noteblockslive:connect_host");

    private static final String HANDLER_NAME = "noteblockslive_http";
    private static final Key LISTENER_KEY = Key.key("noteblockslive", "pack_http");
    private static final Pattern SAFE_NAME = Pattern.compile("[a-z0-9_-]+\\.zip");
    private static final int MAX_HEADER = 8192;

    private GamePortHttp() {}

    public static boolean install(Path packDir, Logger logger) {
        try {
            Class<?> holder = Class.forName("io.papermc.paper.network.ChannelInitializeListenerHolder");
            Class<?> listenerType = Class.forName("io.papermc.paper.network.ChannelInitializeListener");

            Object listener = Proxy.newProxyInstance(
                    GamePortHttp.class.getClassLoader(),
                    new Class<?>[]{listenerType},
                    (proxy, method, args) -> {
                        if (method.getName().equals("afterInitChannel") && args != null && args[0] instanceof Channel channel) {
                            if (channel.pipeline().get(HANDLER_NAME) == null)
                                channel.pipeline().addFirst(HANDLER_NAME, new Sniffer(packDir, logger));
                            return null;
                        }

                        return switch (method.getName()) {
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            case "toString" -> "NoteblocksLive pack HTTP";
                            default -> null;
                        };
                    }
            );

            if ((boolean) holder.getMethod("hasListener", Key.class).invoke(null, LISTENER_KEY))
                holder.getMethod("removeListener", Key.class).invoke(null, LISTENER_KEY);

            holder.getMethod("addListener", Key.class, listenerType).invoke(null, LISTENER_KEY, listener);
            return true;
        } catch (ReflectiveOperationException | LinkageError e) {
            logger.log(Level.WARNING, "Could not serve packs on the game port; using the separate pack server only.", e);
            return false;
        }
    }

    public static void uninstall() {
        try {
            Class<?> holder = Class.forName("io.papermc.paper.network.ChannelInitializeListenerHolder");
            holder.getMethod("removeListener", Key.class).invoke(null, LISTENER_KEY);
        } catch (ReflectiveOperationException | LinkageError ignored) {
        }
    }

    private static final class Sniffer extends ChannelInboundHandlerAdapter {
        private final Path packDir;
        private final Logger logger;
        private ByteBuf buffer;
        private boolean http;

        Sniffer(Path packDir, Logger logger) {
            this.packDir = packDir;
            this.logger = logger;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf incoming)) {
                ctx.fireChannelRead(msg);
                return;
            }

            if (buffer == null) buffer = incoming;
            else {
                ByteBuf merged = Unpooled.buffer(buffer.readableBytes() + incoming.readableBytes());
                merged.writeBytes(buffer);
                merged.writeBytes(incoming);
                buffer.release();
                incoming.release();
                buffer = merged;
            }

            if (!http) {
                int prefix = httpPrefixLength(buffer);

                if (prefix < 0) {
                    // Minecraft (or anything else): remember the handshake host and get out of the way.
                    recordHandshakeHost(ctx.channel(), buffer);
                    ByteBuf pass = buffer;
                    buffer = null;
                    ctx.pipeline().remove(this);
                    ctx.fireChannelRead(pass);
                    return;
                }

                if (prefix < 4) return; // could still become "GET " / "HEAD"
                http = true;
            }

            String request = buffer.toString(StandardCharsets.ISO_8859_1);
            int end = request.indexOf("\r\n\r\n");

            if (end < 0) {
                if (buffer.readableBytes() > MAX_HEADER) ctx.close();
                return;
            }

            buffer.release();
            buffer = null;
            respond(ctx, request.substring(0, request.indexOf("\r\n")));
        }

        private void respond(ChannelHandlerContext ctx, String requestLine) {
            Channel channel = ctx.channel();

            // This connection is plain HTTP from here on: drop the Minecraft handlers.
            for (String name : List.copyOf(channel.pipeline().names())) {
                if (name.equals(HANDLER_NAME) || name.startsWith("DefaultChannelPipeline$TailContext")) continue;
                try {
                    channel.pipeline().remove(name);
                } catch (Exception ignored) {
                }
            }

            String[] parts = requestLine.split(" ");
            boolean head = parts.length > 0 && parts[0].equals("HEAD");
            String path = parts.length > 1 ? parts[1] : "";
            int query = path.indexOf('?');
            if (query >= 0) path = path.substring(0, query);

            Path file = null;

            if (path.startsWith("/packs/")) {
                String name = path.substring("/packs/".length());
                Path candidate = packDir.resolve(name);
                if (SAFE_NAME.matcher(name).matches() && Files.isRegularFile(candidate)) file = candidate;
            }

            try {
                if (file == null) {
                    String body = "Not found";
                    channel.write(Unpooled.copiedBuffer(
                            "HTTP/1.1 404 Not Found\r\nContent-Type: text/plain\r\nContent-Length: " + body.length()
                                    + "\r\nConnection: close\r\n\r\n" + body, StandardCharsets.ISO_8859_1));
                    channel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
                    return;
                }

                long size = Files.size(file);
                channel.write(Unpooled.copiedBuffer(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nContent-Length: " + size
                                + "\r\nConnection: close\r\n\r\n", StandardCharsets.ISO_8859_1));

                if (!head) channel.write(new DefaultFileRegion(file.toFile(), 0, size));
                channel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
            } catch (Exception e) {
                logger.log(Level.FINE, "Pack HTTP response failed", e);
                channel.close();
            }
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            if (buffer != null) {
                buffer.release();
                buffer = null;
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            if (http) ctx.close();
            else ctx.fireExceptionCaught(cause);
        }

        /*
         * Returns how many leading bytes match "GET " or "HEAD" (4 = full match), or -1 if it cannot be HTTP.
         */
        private static int httpPrefixLength(ByteBuf buf) {
            int readable = Math.min(4, buf.readableBytes());
            outer:
            for (String method : new String[]{"GET ", "HEAD"}) {
                for (int i = 0; i < readable; i++)
                    if (buf.getByte(buf.readerIndex() + i) != method.charAt(i)) continue outer;
                return readable;
            }
            return -1;
        }

        /*
         * Reads (without consuming) the server address from a Minecraft handshake packet:
         * VarInt length, VarInt id (0), VarInt protocol, String address, unsigned short port.
         */
        private static void recordHandshakeHost(Channel channel, ByteBuf buf) {
            try {
                int[] index = {buf.readerIndex()};
                readVarInt(buf, index);
                if (readVarInt(buf, index) != 0) return;
                readVarInt(buf, index);

                int length = readVarInt(buf, index);
                if (length <= 0 || length > 1024 || index[0] + length + 2 > buf.writerIndex()) return;

                String host = buf.toString(index[0], length, StandardCharsets.UTF_8);
                index[0] += length;
                int port = buf.getUnsignedShort(index[0]);

                int nul = host.indexOf('\0'); // Forge appends markers after a NUL
                if (nul >= 0) host = host.substring(0, nul);
                if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
                if (host.isBlank()) return;
                if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";

                channel.attr(CONNECT_HOST).set(host + ":" + port);
            } catch (IndexOutOfBoundsException ignored) {
            }
        }

        private static int readVarInt(ByteBuf buf, int[] index) {
            int value = 0;
            for (int shift = 0; shift < 35; shift += 7) {
                byte b = buf.getByte(index[0]++);
                value |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return value;
            }
            throw new IndexOutOfBoundsException("VarInt too long");
        }
    }
}
