package ru.snowy.traptest;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Minimal local SOCKS5 server (CONNECT only, no auth).
 * Every CONNECT target is logged; payload is spliced through byte-for-byte
 * with byte counters and first-bytes hex dumps per direction.
 * Connections to the game gate (port 9929) additionally feed GateDecoder,
 * which cuts the stream into frames and decrypts bodies live.
 */
final class SocksServer {
    private final TunnelService vpn;
    private final Consumer<String> logger;
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();
    private final List<Client> clients = Collections.synchronizedList(new ArrayList<Client>());
    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private File logFile;
    // Файл лога пишем через один постоянно открытый поток: раньше
    // FileOutputStream открывался и закрывался на КАЖДУЮ строку, что
    // на BlueStacks сильно тормозило потоки захвата и запаздывал лог.
    private FileOutputStream logOut;
    private int logSinceFlush;
    private final Object logLock = new Object();

    SocksServer(TunnelService vpn, Consumer<String> logger) {
        this.vpn = vpn;
        this.logger = logger;
    }

    void setLogFile(File f) {
        logFile = f;
    }

    void start(int port) throws IOException {
        serverSocket = new ServerSocket();
        serverSocket.bind(new InetSocketAddress("127.0.0.1", port));
        if (logFile != null) {
            try {
                logOut = new FileOutputStream(logFile, true);
            } catch (IOException ignored) {
            }
        }
        running = true;
        acceptThread = new Thread(this::acceptLoop, "socks-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    void stop() {
        running = false;
        synchronized (logLock) {
            if (logOut != null) {
                try {
                    logOut.flush();
                    logOut.close();
                } catch (IOException ignored) {
                }
                logOut = null;
            }
        }
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        for (Socket s : openSockets) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        openSockets.clear();
        synchronized (clients) {
            for (Client c : clients) {
                c.closeBoth();
            }
            clients.clear();
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                openSockets.add(s);
                Thread t = new Thread(() -> handleClient(s), "socks-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) {
                    log("accept error: " + e.getMessage());
                }
                return;
            }
        }
    }

    private void handleClient(Socket clientSock) {
        Client client = new Client(clientSock);
        clients.add(client);
        Socket targetSock = null;
        try {
            InputStream in = clientSock.getInputStream();
            OutputStream out = clientSock.getOutputStream();

            // Greeting: VER, NMETHODS, METHODS...
            int ver = in.read();
            int nMethods = in.read();
            if (ver < 0 || nMethods < 0) return;
            byte[] methods = new byte[nMethods];
            readFully(in, methods);
            out.write(new byte[]{5, 0}); // no auth
            out.flush();

            // Request: VER, CMD, RSV, ATYP, ADDR, PORT
            int[] hdr = readNBytes(in, 4);
            if (hdr == null) return;
            int cmd = hdr[1];
            int atyp = hdr[3];
            String host;
            if (atyp == 1) {
                byte[] ip = readNBytesBytes(in, 4);
                if (ip == null) return;
                host = InetAddress.getByAddress(ip).getHostAddress();
            } else if (atyp == 3) {
                int len = in.read();
                if (len < 0) return;
                byte[] dom = readNBytesBytes(in, len);
                if (dom == null) return;
                host = new String(dom, StandardCharsets.UTF_8);
            } else if (atyp == 4) {
                byte[] ip = readNBytesBytes(in, 16);
                if (ip == null) return;
                host = InetAddress.getByAddress(ip).getHostAddress();
            } else {
                writeReply(out, 8); // address type not supported
                return;
            }
            int port = (readByte(in) << 8) | readByte(in);

            if (cmd != 1) {
                log("CONNECT rejected (cmd=" + cmd + ") " + host + ":" + port);
                writeReply(out, 7); // command not supported
                return;
            }

            log("CONNECT " + host + ":" + port);

            InetAddress addr;
            try {
                addr = resolveFirst(host);
            } catch (IOException e) {
                log("DNS fail " + host + ": " + e.getMessage());
                writeReply(out, 4); // host unreachable
                return;
            }

            targetSock = new Socket();
            openSockets.add(targetSock);
            vpn.protect(targetSock);
            try {
                targetSock.connect(new InetSocketAddress(addr, port), 15000);
            } catch (IOException e) {
                log("DIAL FAIL " + host + ":" + port + " " + e.getMessage());
                writeReply(out, 5); // connection refused
                return;
            }
            client.target = targetSock;
            writeReply(out, 0);

            String label = host + ":" + port;
            if (port == 9929) {
                client.gate = new GateDecoder(this::log);
                log("GATE capture started for " + label);
            }
            final Socket targetFinal = targetSock;
            Thread up = new Thread(() -> {
                if (port == 9929) {
                    gatePumpUp(clientSock, targetFinal, label, client);
                } else {
                    pump(clientSock, targetFinal, label, "up", client);
                }
            }, "splice-up");
            Thread down = new Thread(() -> pump(targetFinal, clientSock, label, "down", client), "splice-down");
            up.setDaemon(true);
            down.setDaemon(true);
            up.start();
            down.start();
            up.join();
            down.join();
            client.closeBoth();
            log("CLOSE " + label + " up=" + client.upBytes + "B down=" + client.downBytes
                    + "B firstUp=" + hex(client.firstUp) + " firstDown=" + hex(client.firstDown));
        } catch (Exception e) {
            if (running) {
                log("client error: " + e.getMessage());
            }
        } finally {
            clients.remove(client);
            openSockets.remove(clientSock);
            if (targetSock != null) openSockets.remove(targetSock);
            client.closeBoth();
        }
    }

    private void pump(Socket from, Socket to, String label, String dir, Client client) {
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                captureFirst(client, dir, buf, n);
                GateDecoder g = client.gate;
                if (g != null) {
                    g.feed(dir, buf, 0, n);
                }
                if ("up".equals(dir)) {
                    client.upBytes += n;
                } else {
                    client.downBytes += n;
                }
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            try {
                to.shutdownOutput();
            } catch (Exception ignored) {
            }
        }
    }

    // Upstream гейт-потока: ТОЛЬКО чтение. Кадры уходят серверу байт-в-байт
    // как прислал клиент; копия потока уходит в GateDecoder на расшифровку.
    // Вставок/перешифровки нет (ранняя версия с ними рвала соединение -10013).
    private void gatePumpUp(Socket from, Socket to, String label, Client client) {
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            byte[] buf = new byte[16384];
            ByteArrayOutputStream pend = new ByteArrayOutputStream();
            GateDecoder g = client.gate;
            while (!client.gateClosed) {
                int n = in.read(buf);
                if (n < 0) break;
                if (n == 0) continue;
                client.upBytes += n;
                pend.write(buf, 0, n);
                boolean fallback = false;
                while (!fallback) {
                    byte[] all = pend.toByteArray();
                    if (all.length < 10) break;
                    if (all[0] != (byte) 0x70 || all[1] != (byte) 0xA3) {
                        int found = -1;
                        for (int i = 1; i + 1 < all.length; i++) {
                            if (all[i] == (byte) 0x70 && all[i + 1] == (byte) 0xA3) {
                                found = i;
                                break;
                            }
                        }
                        if (found < 0) {
                            if (all.length > 65536) {
                                synchronized (client.targetWriteLock) {
                                    out.write(all, 0, all.length - 1);
                                    out.flush();
                                }
                                pend.reset();
                                pend.write(all[all.length - 1]);
                            }
                            break;
                        }
                        synchronized (client.targetWriteLock) {
                            out.write(all, 0, found);
                            out.flush();
                        }
                        pend.reset();
                        pend.write(all, found, all.length - found);
                        continue;
                    }
                    int nameLen = ((all[4] & 0xFF) << 8) | (all[5] & 0xFF);
                    if (nameLen > 200) {
                        synchronized (client.targetWriteLock) {
                            out.write(all, 0, 2);
                            out.flush();
                        }
                        pend.reset();
                        pend.write(all, 2, all.length - 2);
                        continue;
                    }
                    int headerLen = 10 + nameLen;
                    if (all.length < headerLen) break;
                    long bodyLen = ((long) (all[6 + nameLen] & 0xFF) << 24)
                            | ((all[7 + nameLen] & 0xFFL) << 16)
                            | ((all[8 + nameLen] & 0xFFL) << 8)
                            | (all[9 + nameLen] & 0xFFL);
                    if (bodyLen > 1000000) {
                        synchronized (client.targetWriteLock) {
                            out.write(all, 0, 2);
                            out.flush();
                        }
                        pend.reset();
                        pend.write(all, 2, all.length - 2);
                        continue;
                    }
                    int frameLen = headerLen + (int) bodyLen;
                    if (all.length < frameLen) break;
                    byte[] frame = Arrays.copyOf(all, frameLen);
                    pend.reset();
                    if (all.length > frameLen) {
                        pend.write(all, frameLen, all.length - frameLen);
                    }
                    String name = new String(frame, 6, nameLen, StandardCharsets.UTF_8);
                    byte[] body = Arrays.copyOfRange(frame, headerLen, frameLen);
                    if (g != null) {
                        g.feed("up", frame, 0, frame.length);
                    }
                    synchronized (client.targetWriteLock) {
                        out.write(frame);
                        out.flush();
                        client.gateClientIdx++;
                    }
                }
            }
        } catch (IOException ignored) {
        } finally {
            client.gateClosed = true;
            try {
                to.shutdownOutput();
            } catch (Exception ignored) {
            }
        }
    }

    private static void writeVarint(ByteArrayOutputStream o, long v) {
        while (true) {
            int b = (int) (v & 0x7F);
            v >>>= 7;
            if (v == 0) {
                o.write(b);
                return;
            }
            o.write(b | 0x80);
        }
    }

    private static void writeVarField(ByteArrayOutputStream o, int fn, int wt, long v) {
        writeVarint(o, (fn << 3) | wt);
        writeVarint(o, v);
    }

    private static void writeBytesField(ByteArrayOutputStream o, int fn, byte[] b) {
        writeVarint(o, (fn << 3) | 2);
        writeVarint(o, b.length);
        o.write(b, 0, b.length);
    }

    private static void writeFrame(OutputStream out, int f2, String name, byte[] encBody)
            throws IOException {
        byte[] nb = name.getBytes(StandardCharsets.US_ASCII);
        out.write(0x70);
        out.write(0xA3);
        out.write((f2 >> 8) & 0xFF);
        out.write(f2 & 0xFF);
        out.write((nb.length >> 8) & 0xFF);
        out.write(nb.length & 0xFF);
        out.write(nb);
        int len = encBody.length;
        out.write((len >>> 24) & 0xFF);
        out.write((len >>> 16) & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write(len & 0xFF);
        out.write(encBody);
        out.flush();
    }

    private void captureFirst(Client client, String dir, byte[] buf, int n) {
        byte[] dst = "up".equals(dir) ? client.firstUp : client.firstDown;
        int[] filled = "up".equals(dir) ? client.firstUpLen : client.firstDownLen;
        int room = dst.length - filled[0];
        if (room > 0) {
            int take = Math.min(room, n);
            System.arraycopy(buf, 0, dst, filled[0], take);
            filled[0] += take;
        }
    }

    private InetAddress resolveFirst(String host) throws IOException {
        InetAddress[] all = InetAddress.getAllByName(host);
        for (InetAddress a : all) {
            if (a instanceof Inet4Address) return a;
        }
        return all[0];
    }

    private void writeReply(OutputStream out, int status) throws IOException {
        out.write(new byte[]{5, (byte) status, 0, 1, 0, 0, 0, 0, 0, 0});
        out.flush();
    }

    private int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new IOException("EOF");
        return b;
    }

    private void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new IOException("EOF");
            off += n;
        }
    }

    private int[] readNBytes(InputStream in, int n) throws IOException {
        byte[] b = readNBytesBytes(in, n);
        if (b == null) return null;
        int[] r = new int[b.length];
        for (int i = 0; i < b.length; i++) r[i] = b[i] & 0xFF;
        return r;
    }

    private byte[] readNBytesBytes(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        readFully(in, b);
        return b;
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }

    private void log(String msg) {
        String line = msg;
        logger.accept(line);
        synchronized (logLock) {
            if (logOut != null) {
                try {
                    logOut.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    if (++logSinceFlush >= 20) {
                        logOut.flush();
                        logSinceFlush = 0;
                    }
                } catch (IOException ignored) {
                }
            }
        }
    }

    final class Client {
        final Socket clientSock;
        volatile Socket target;
        volatile GateDecoder gate;
        final Object targetWriteLock = new Object();
        volatile boolean gateClosed;
        int gateClientIdx;
        volatile long upBytes;
        volatile long downBytes;
        final byte[] firstUp = new byte[16];
        final byte[] firstDown = new byte[16];
        final int[] firstUpLen = {0};
        final int[] firstDownLen = {0};
        private boolean closed;

        Client(Socket s) {
            this.clientSock = s;
        }

        synchronized void closeBoth() {
            if (closed) return;
            closed = true;
            try {
                clientSock.close();
            } catch (Exception ignored) {
            }
            Socket t = target;
            if (t != null) {
                try {
                    t.close();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
