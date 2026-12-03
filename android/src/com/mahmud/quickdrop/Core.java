package com.mahmud.quickdrop;

import org.json.JSONObject;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Network core: LAN discovery (UDP broadcast) + raw TCP transfer. No Android deps. */
public class Core {
    public static final int UDP_PORT = 47820, TCP_PORT = 47821, BUF = 1 << 20;

    public static class Device {
        public String id, name, os, ip; public int port; public long seen;
    }

    public interface FileSink {
        OutputStream out();
        void commit() throws IOException;
        void abort();
    }

    public interface Listener {
        void onDevices(List<Device> devices);
        void onProgress(String dir, String name, long done, long total, double speed);
        void onText(String text, String from);
        FileSink openFile(String name, long size, String from) throws IOException;
        void onFileDone(String name, long size, String from, FileSink sink);
        void onTransferActive(boolean active);
    }

    /** One item to send. */
    public static class Item {
        public String text; public String name; public long size; public InputStream in;
        public static Item text(String t) { Item i = new Item(); i.text = t; return i; }
        public static Item file(String n, long s, InputStream in) { Item i = new Item(); i.name = n; i.size = s; i.in = in; return i; }
    }

    public final String id, name, os;
    private final Listener l;
    private final Map<String, Device> devices = new ConcurrentHashMap<>();
    private DatagramSocket udp;
    private ServerSocket server;
    private volatile boolean running;
    private int active = 0;

    public Core(String id, String name, String os, Listener l) { this.id = id; this.name = name; this.os = os; this.l = l; }

    public void start() throws IOException {
        running = true;
        udp = new DatagramSocket(null);
        udp.setReuseAddress(true);
        udp.setBroadcast(true);
        udp.bind(new InetSocketAddress(UDP_PORT));
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.setReceiveBufferSize(4 << 20);
        server.bind(new InetSocketAddress(TCP_PORT));
        thread(this::udpLoop);
        thread(this::announceLoop);
        thread(() -> {
            while (running) {
                try { Socket s = server.accept(); thread(() -> handle(s)); } catch (IOException e) { if (!running) return; }
            }
        });
    }

    public void stop() {
        running = false;
        try { udp.close(); } catch (Exception ignored) {}
        try { server.close(); } catch (Exception ignored) {}
    }

    public List<Device> devices() { return new ArrayList<>(devices.values()); }
    public Device device(String id) { return devices.get(id); }

    private static void thread(Runnable r) { Thread t = new Thread(r); t.setDaemon(true); t.start(); }

    private byte[] packet(boolean reply) {
        try {
            JSONObject o = new JSONObject();
            o.put("a", "qdrop"); o.put("id", id); o.put("n", name); o.put("p", TCP_PORT); o.put("o", os);
            if (reply) o.put("r", true);
            return o.toString().getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) { return new byte[0]; }
    }

    private static List<InetAddress> broadcasts() {
        List<InetAddress> out = new ArrayList<>();
        try { out.add(InetAddress.getByName("255.255.255.255")); } catch (Exception ignored) {}
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getBroadcast() != null) out.add(ia.getBroadcast());
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private void announceLoop() {
        int n = 0;
        while (running) {
            byte[] p = packet(false);
            for (InetAddress a : broadcasts()) {
                try { udp.send(new DatagramPacket(p, p.length, a, UDP_PORT)); } catch (Exception ignored) {}
            }
            boolean changed = false;
            long now = System.currentTimeMillis();
            for (Iterator<Device> it = devices.values().iterator(); it.hasNext(); ) {
                if (now - it.next().seen > 9000) { it.remove(); changed = true; }
            }
            if (changed) l.onDevices(devices());
            n++;
            try { Thread.sleep(n < 5 ? 700 : 2000); } catch (InterruptedException e) { return; }
        }
    }

    /** Announce right now (e.g. when the app comes to the foreground or WiFi changes). */
    public void poke() {
        thread(() -> {
            byte[] p = packet(false);
            for (InetAddress a : broadcasts()) {
                try { udp.send(new DatagramPacket(p, p.length, a, UDP_PORT)); } catch (Exception ignored) {}
            }
        });
    }

    private void udpLoop() {
        byte[] buf = new byte[2048];
        while (running) {
            try {
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                udp.receive(dp);
                JSONObject o = new JSONObject(new String(dp.getData(), 0, dp.getLength(), StandardCharsets.UTF_8));
                if (!"qdrop".equals(o.optString("a"))) continue;
                String did = o.optString("id");
                if (did.isEmpty() || did.equals(id)) continue;
                String ip = dp.getAddress().getHostAddress();
                Device d = devices.get(did);
                boolean isNew = d == null || !ip.equals(d.ip);
                if (d == null) { d = new Device(); d.id = did; devices.put(did, d); }
                d.name = o.optString("n"); d.os = o.optString("o"); d.ip = ip; d.port = o.optInt("p", TCP_PORT);
                d.seen = System.currentTimeMillis();
                if (isNew) {
                    if (!o.optBoolean("r")) {
                        byte[] p = packet(true);
                        try { udp.send(new DatagramPacket(p, p.length, dp.getAddress(), UDP_PORT)); } catch (Exception ignored) {}
                    }
                    l.onDevices(devices());
                }
            } catch (Exception e) {
                if (!running) return;
            }
        }
    }

    private synchronized void setActive(int delta) {
        boolean before = active > 0;
        active += delta;
        boolean after = active > 0;
        if (before != after) l.onTransferActive(after);
    }

    private static void tune(Socket s) throws SocketException {
        s.setTcpNoDelay(true);
        s.setSendBufferSize(4 << 20);
        s.setReceiveBufferSize(4 << 20);
    }

    // ---------------- receive ----------------
    private void handle(Socket s) {
        setActive(1);
        try (Socket sock = s) {
            tune(sock);
            DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream(), BUF));
            byte[] buf = new byte[BUF];
            while (true) {
                int hl;
                try { hl = in.readInt(); } catch (EOFException eof) { break; }
                if (hl <= 0 || hl > 65536) return;
                byte[] hb = new byte[hl];
                in.readFully(hb);
                JSONObject h = new JSONObject(new String(hb, StandardCharsets.UTF_8));
                String t = h.optString("t");
                long size = h.optLong("s", -1);
                String from = h.optString("from", "");
                if (size < 0) return;
                if ("text".equals(t)) {
                    if (size > (16 << 20)) return;
                    byte[] tb = new byte[(int) size];
                    in.readFully(tb);
                    l.onText(new String(tb, StandardCharsets.UTF_8), from);
                } else if ("file".equals(t)) {
                    String name = safeName(h.optString("n", "file"));
                    FileSink sink = l.openFile(name, size, from);
                    long done = 0, start = System.nanoTime(), last = 0;
                    boolean ok = false;
                    try {
                        OutputStream out = sink.out();
                        while (done < size) {
                            int n = in.read(buf, 0, (int) Math.min(buf.length, size - done));
                            if (n < 0) break;
                            out.write(buf, 0, n);
                            done += n;
                            long now = System.nanoTime();
                            if (now - last > 200_000_000L) { last = now; l.onProgress("in", name, done, size, done / ((now - start) / 1e9)); }
                        }
                        out.close();
                        ok = done == size;
                    } finally {
                        if (!ok) { sink.abort(); l.onProgress("in-fail", name, done, size, 0); }
                    }
                    if (!ok) return;
                    sink.commit();
                    l.onProgress("in", name, size, size, size / Math.max(1e-6, (System.nanoTime() - start) / 1e9));
                    l.onFileDone(name, size, from, sink);
                } else return;
            }
            sock.getOutputStream().write(1);
            sock.getOutputStream().flush();
        } catch (Exception e) {
            // connection dropped
        } finally {
            setActive(-1);
        }
    }

    static String safeName(String n) {
        n = n.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1);
        n = n.replaceAll("[<>:\"|?*\\x00-\\x1f]", "_").trim();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) n = "file";
        return n;
    }

    // ---------------- send ----------------
    /** Sends items in one connection. Blocking; call from a background thread. */
    public void send(String deviceId, List<Item> items) throws IOException {
        Device d = devices.get(deviceId);
        if (d == null) throw new IOException("Device not found");
        setActive(1);
        try (Socket s = new Socket()) {
            tune(s);
            s.connect(new InetSocketAddress(d.ip, d.port), 5000);
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), BUF));
            byte[] buf = new byte[BUF];
            for (Item it : items) {
                JSONObject h = new JSONObject();
                try {
                    h.put("from", name);
                    if (it.text != null) { h.put("t", "text"); h.put("s", it.text.getBytes(StandardCharsets.UTF_8).length); }
                    else { h.put("t", "file"); h.put("n", it.name); h.put("s", it.size); }
                } catch (Exception ignored) {}
                byte[] hb = h.toString().getBytes(StandardCharsets.UTF_8);
                out.writeInt(hb.length);
                out.write(hb);
                if (it.text != null) {
                    out.write(it.text.getBytes(StandardCharsets.UTF_8));
                    continue;
                }
                long done = 0, start = System.nanoTime(), last = 0;
                try (InputStream in = it.in) {
                    while (done < it.size) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, it.size - done));
                        if (n < 0) throw new IOException("File ended early: " + it.name);
                        out.write(buf, 0, n);
                        done += n;
                        long now = System.nanoTime();
                        if (now - last > 200_000_000L) { last = now; l.onProgress("out", it.name, done, it.size, done / ((now - start) / 1e9)); }
                    }
                } catch (IOException e) {
                    l.onProgress("out-fail", it.name, done, it.size, 0);
                    throw e;
                }
                out.flush();
                l.onProgress("out", it.name, it.size, it.size, it.size / Math.max(1e-6, (System.nanoTime() - start) / 1e9));
            }
            out.flush();
            s.shutdownOutput();
            s.setSoTimeout(60000);
            if (s.getInputStream().read() != 1) throw new IOException("Receiver did not confirm");
        } finally {
            setActive(-1);
        }
    }
}
