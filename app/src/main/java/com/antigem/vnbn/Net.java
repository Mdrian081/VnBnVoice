package com.antigem.vnbn;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Network layer built for unreliable / restricted mobile networks:
 *  - system DNS, then DNS-over-HTTPS (Cloudflare 1.1.1.1 / Google 8.8.8.8), then last-known IPs
 *  - tries every resolved IPv4/IPv6 address with short per-address connect timeouts
 *  - remembers the last working IP for each host (also across restarts)
 *  - optional HTTP proxy (CONNECT tunnel) and optional relay base URL
 *  - speaks plain HTTP/1.1 over our own sockets so all of the above works for REST and WebSocket alike
 */
public final class Net {
    public static final String OFFICIAL_ROOT = "https://generativelanguage.googleapis.com";

    public interface Store {
        String get(String k, String d);
        void put(String k, String v);
    }

    public interface Abort {
        boolean aborted();
    }

    public static final Abort NONE = new Abort() {
        @Override public boolean aborted() { return false; }
    };

    public static final class Resp {
        public final int code;
        public final String body;
        public Resp(int code, String body) { this.code = code; this.body = body; }
        public boolean ok() { return code >= 200 && code < 300; }
    }

    private Net() {}

    // ------------------------------------------------------------ configuration

    /** Base root for API URLs: relay URL if configured, else the official Google host. */
    public static String root(Store st) {
        String r = st == null ? "" : st.get("relay_base", "");
        if (r == null) r = "";
        r = r.trim();
        if (r.isEmpty()) return OFFICIAL_ROOT;
        if (!r.startsWith("http://") && !r.startsWith("https://")) r = "https://" + r;
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        // Tolerate a pasted full API base such as https://host/v1beta/models/
        int i = r.indexOf("/v1beta");
        if (i > 0) r = r.substring(0, i);
        return r;
    }

    public static String apiUrl(Store st, String model, String method, String query) {
        String u = root(st) + "/v1beta/models/" + model + ":" + method;
        if (query != null && !query.isEmpty()) u += "?" + query;
        return u;
    }

    /** {host, port, pathAndQuery, tls("1"/"0")} for the Live API WebSocket. */
    public static String[] wsEndpoint(Store st, String apiKey) throws IOException {
        String r = root(st);
        boolean tls;
        String rest;
        if (r.startsWith("https://")) { tls = true; rest = r.substring(8); }
        else if (r.startsWith("http://")) { tls = false; rest = r.substring(7); }
        else throw new IOException("relay URL ভুল");
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        String prefix = slash < 0 ? "" : rest.substring(slash);
        String host;
        int port;
        if (authority.startsWith("[")) {
            int e = authority.indexOf(']');
            if (e < 0) throw new IOException("relay URL ভুল");
            host = authority.substring(1, e);
            if (e + 1 < authority.length() && authority.charAt(e + 1) == ':') port = Integer.parseInt(authority.substring(e + 2));
            else port = tls ? 443 : 80;
        } else if (authority.contains(":")) {
            int c = authority.lastIndexOf(':');
            host = authority.substring(0, c);
            try { port = Integer.parseInt(authority.substring(c + 1)); } catch (Exception e) { throw new IOException("relay URL ভুল"); }
        } else {
            host = authority;
            port = tls ? 443 : 80;
        }
        if (host.isEmpty() || port <= 0 || port > 65535) throw new IOException("relay URL ভুল");
        String path = prefix + "/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key="
                + URLEncoder.encode(apiKey, "UTF-8");
        return new String[]{host, String.valueOf(port), path, tls ? "1" : "0"};
    }

    /** {host, port} of the optional HTTP proxy, or null. */
    public static String[] proxy(Store st) {
        String p = st == null ? "" : st.get("proxy_addr", "");
        if (p == null) return null;
        p = p.trim();
        if (p.isEmpty()) return null;
        if (p.startsWith("http://")) p = p.substring(7);
        if (p.startsWith("https://")) p = p.substring(8);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.contains("@")) {
            String userinfo = p.substring(0, p.lastIndexOf('@'));
            if (st != null && userinfo.contains(":")) {
                try { st.put("proxy_auth", java.net.URLDecoder.decode(userinfo, "UTF-8")); } catch (Exception ignored) {}
            }
            p = p.substring(p.lastIndexOf('@') + 1);
        }
        String host;
        int port = 8080;
        if (p.startsWith("[")) {
            int e = p.indexOf(']');
            if (e < 0) return null;
            host = p.substring(1, e);
            if (e + 1 < p.length() && p.charAt(e + 1) == ':') {
                try { port = Integer.parseInt(p.substring(e + 2)); } catch (Exception ex) { return null; }
            }
        } else if (p.contains(":")) {
            int c = p.lastIndexOf(':');
            host = p.substring(0, c);
            try { port = Integer.parseInt(p.substring(c + 1)); } catch (Exception ex) { return null; }
        } else {
            host = p;
        }
        if (host.isEmpty() || port <= 0 || port > 65535) return null;
        return new String[]{host, String.valueOf(port)};
    }

    /** Bracket an IPv6 literal for Host/CONNECT headers; leave hostnames and IPv4 untouched. */
    public static String bracketHost(String host) {
        if (host == null) return "";
        if (host.contains(":") && !host.startsWith("[")) return "[" + host + "]";
        return host;
    }

    // ------------------------------------------------------------ DNS (system + DoH + cache)

    private static final class DnsEntry {
        final List<String> ips;
        final long at;
        DnsEntry(List<String> ips, long at) { this.ips = ips; this.at = at; }
    }

    private static final Map<String, DnsEntry> DNS = new ConcurrentHashMap<>();
    private static final Map<String, String> LAST_GOOD = new ConcurrentHashMap<>();
    private static final ExecutorService DNS_POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "vnbn-dns");
        t.setDaemon(true);
        return t;
    });

    private static final Pattern DOH_OBJ = Pattern.compile("\\{([^{}]*)\\}");
    private static final Pattern DOH_TYPE = Pattern.compile("\"type\"\\s*:\\s*(\\d+)");
    private static final Pattern DOH_DATA = Pattern.compile("\"data\"\\s*:\\s*\"([^\"]+)\"");

    public static void clearDnsCache() {
        DNS.clear();
    }

    private static String safeKey(String host) {
        return host.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private static void addUnique(List<String> list, String s) {
        if (s == null) return;
        s = s.trim();
        if (!s.isEmpty() && !list.contains(s)) list.add(s);
    }

    private static void addAllUnique(List<String> list, List<String> more) {
        if (more == null) return;
        for (String s : more) addUnique(list, s);
    }

    private static List<String> systemResolve(String host) {
        Future<InetAddress[]> f = null;
        try {
            f = DNS_POOL.submit(() -> InetAddress.getAllByName(host));
            InetAddress[] arr = f.get(2500, TimeUnit.MILLISECONDS);
            List<String> out = new ArrayList<>();
            if (arr != null) for (InetAddress a : arr) {
                if (a != null && a.getHostAddress() != null) addUnique(out, a.getHostAddress());
            }
            return out;
        } catch (Throwable e) {
            if (f != null) f.cancel(true);
            return new ArrayList<>();
        }
    }

    private static List<String> dohResolve(String host) {
        List<String> out = new ArrayList<>();
        String[][] eps = {{"1.1.1.1", "cloudflare-dns.com"}, {"8.8.8.8", "dns.google"}};
        for (String[] ep : eps) {
            boolean reachable = false;
            for (String type : new String[]{"A", "AAAA"}) {
                try {
                    String path;
                    if ("cloudflare-dns.com".equals(ep[1])) {
                        path = "/dns-query?name=" + URLEncoder.encode(host, "UTF-8") + "&type=" + type;
                    } else {
                        path = "/resolve?name=" + URLEncoder.encode(host, "UTF-8") + "&type=" + type;
                    }
                    String body = rawHttpsGetByIp(ep[0], ep[1], path, 1800);
                    reachable = true;
                    boolean wantV4 = "A".equals(type);
                    Matcher m = DOH_OBJ.matcher(body);
                    while (m.find()) {
                        String obj = m.group(1);
                        Matcher td = DOH_TYPE.matcher(obj);
                        Matcher dd = DOH_DATA.matcher(obj);
                        if (!td.find() || !dd.find()) continue;
                        int t;
                        try { t = Integer.parseInt(td.group(1)); } catch (Exception ignored) { continue; }
                        if ((wantV4 && t == 1) || (!wantV4 && t == 28)) {
                            String ip = dd.group(1);
                            if (looksLikeIp(ip)) addUnique(out, ip);
                        }
                    }
                } catch (Exception ignored) {}
                if (!reachable) break; // this DoH endpoint is unreachable; try the next one
            }
            if (!out.isEmpty()) break;
        }
        return out;
    }

    private static boolean looksLikeIp(String s) {
        if (s == null || s.isEmpty() || s.length() > 64) return false;
        boolean v4 = s.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}");
        boolean v6 = s.contains(":") && s.matches("[0-9a-fA-F:.]+");
        return v4 || v6;
    }

    private static boolean isIpLiteral(String host) {
        if (host == null) return false;
        if (host.startsWith("[") && host.endsWith("]")) return true;
        return host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}") || (host.contains(":") && host.matches("[0-9a-fA-F:.]+"));
    }

    private static List<String> orderIps(Store st, String host, List<String> ips) {
        List<String> out = new ArrayList<>(ips);
        if (st != null && !LAST_GOOD.containsKey(host)) {
            String saved = st.get("lastgood_" + safeKey(host), "");
            if (saved != null && !saved.trim().isEmpty()) LAST_GOOD.put(host, saved.trim());
        }
        String lg = LAST_GOOD.get(host);
        if (lg != null) {
            if (out.remove(lg)) out.add(0, lg);
            else out.add(lg); // still worth one try as the last candidate
        }
        return out;
    }

    private static List<String> resolve(Store st, String host, boolean force) {
        if (isIpLiteral(host)) {
            List<String> one = new ArrayList<>();
            addUnique(one, host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host);
            return one;
        }
        long now = System.currentTimeMillis();
        DnsEntry de = DNS.get(host);
        if (!force && de != null && now - de.at < 300000L && !de.ips.isEmpty()) {
            return orderIps(st, host, de.ips);
        }
        List<String> ips = new ArrayList<>();
        addAllUnique(ips, systemResolve(host));
        if (ips.isEmpty()) addAllUnique(ips, dohResolve(host));
        if (ips.isEmpty() && st != null) {
            String saved = st.get("dns_" + safeKey(host), "");
            if (saved != null && !saved.isEmpty()) {
                for (String p : saved.split(",")) addUnique(ips, p.trim());
            }
        }
        if (!ips.isEmpty()) {
            DNS.put(host, new DnsEntry(new ArrayList<>(ips), now));
            if (st != null) {
                StringBuilder sb = new StringBuilder();
                for (String ip : ips) {
                    if (sb.length() > 0) sb.append(',');
                    sb.append(ip);
                }
                st.put("dns_" + safeKey(host), sb.toString());
            }
        }
        return orderIps(st, host, ips);
    }

    // ------------------------------------------------------------ socket + TLS

    private static Socket tryConnectIps(Store st, String host, int port, List<String> ips, List<String> tried,
                                        long deadline, Abort abort, AtomicReference<String> lastErrOut) {
        for (String ip : ips) {
            if (ip == null || ip.trim().isEmpty()) continue;
            ip = ip.trim();
            if (tried.contains(ip)) continue;
            if (abort != null && abort.aborted()) return null;
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 150) break;
            tried.add(ip);
            Socket s = null;
            try {
                s = new Socket();
                int per = (int) Math.min(3200L, Math.max(1000L, remain));
                s.connect(new InetSocketAddress(InetAddress.getByName(ip), port), per);
                s.setTcpNoDelay(true);
                LAST_GOOD.put(host, ip);
                if (st != null) st.put("lastgood_" + safeKey(host), ip);
                return s;
            } catch (Exception e) {
                if (s != null) { try { s.close(); } catch (Exception ignored) {} }
                if (lastErrOut != null) {
                    String em = e.getMessage();
                    lastErrOut.set(e.getClass().getSimpleName() + (em == null || em.isEmpty() ? "" : ": " + em));
                }
            }
        }
        return null;
    }

    private static Socket connectDirect(Store st, String host, int port, int timeoutMs, Abort abort) throws IOException {
        if (abort == null) abort = NONE;
        List<String> tried = new ArrayList<>();
        AtomicReference<String> lastErr = new AtomicReference<>("");
        long deadline = System.currentTimeMillis() + Math.max(2500L, timeoutMs + 1000L);
        List<String> ips = resolve(st, host, false);
        Socket s = tryConnectIps(st, host, port, ips, tried, deadline, abort, lastErr);
        if (s != null) return s;
        if (abort.aborted()) throw new IOException("stale");
        // System DNS may be stale/poisoned or all its addresses unreachable: try last-good + DoH answers.
        List<String> extra = new ArrayList<>();
        String lg = LAST_GOOD.get(host);
        if (lg != null) addUnique(extra, lg);
        if (!isIpLiteral(host)) addAllUnique(extra, dohResolve(host));
        List<String> fresh = new ArrayList<>();
        for (String ip : extra) if (!tried.contains(ip)) fresh.add(ip);
        if (!fresh.isEmpty() && System.currentTimeMillis() < deadline + 1500) {
            s = tryConnectIps(st, host, port, fresh, tried, deadline + 1500, abort, lastErr);
            if (s != null) return s;
        }
        if (abort.aborted()) throw new IOException("stale");
        String detail = lastErr.get();
        throw new ConnectException("সংযোগ হয়নি: " + host + (detail == null || detail.isEmpty() ? "" : " (" + detail + ")"));
    }

    public static SSLSocket tlsWrap(Socket plain, String host, int port, int readTimeoutMs) throws IOException {
        SSLSocket s = null;
        try {
            SSLSocketFactory sf = (SSLSocketFactory) SSLSocketFactory.getDefault();
            s = (SSLSocket) sf.createSocket(plain, host, port, true);
            SSLParameters p = s.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS");
            try { p.setServerNames(Collections.singletonList(new SNIHostName(host))); } catch (Exception ignored) {}
            s.setSSLParameters(p);
            s.setSoTimeout(readTimeoutMs);
            s.startHandshake();
            return s;
        } catch (IOException e) {
            if (s != null) { try { s.close(); } catch (Exception ignored) {} }
            else { try { plain.close(); } catch (Exception ignored) {} }
            throw e;
        }
    }

    private static String readSmallHttpHead(InputStream in) throws IOException {
        ByteArrayOutputStream hb = new ByteArrayOutputStream();
        int matched = 0;
        byte[] term = {'\r', '\n', '\r', '\n'};
        while (hb.size() < 16384) {
            int b = in.read();
            if (b == -1) throw new EOFException("tunnel handshake eof");
            hb.write(b);
            if (b == term[matched]) {
                matched++;
                if (matched == 4) break;
            } else {
                matched = (b == '\r') ? 1 : 0;
            }
        }
        return new String(hb.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    /** Plain TCP socket to host:port (optionally through an HTTP CONNECT proxy), ready for TLS. */
    public static Socket connectTunnel(Store st, String host, int port, int timeoutMs) throws IOException {
        return connectTunnel(st, host, port, timeoutMs, NONE);
    }

    public static Socket connectTunnel(Store st, String host, int port, int timeoutMs, Abort abort) throws IOException {
        if (abort == null) abort = NONE;
        String[] px = proxy(st);
        if (px == null) return connectDirect(st, host, port, timeoutMs, abort);
        String phost = px[0];
        int pport = Integer.parseInt(px[1]);
        Socket s = connectDirect(st, phost, pport, timeoutMs, abort);
        try {
            s.setSoTimeout(timeoutMs);
            String auth = st == null ? "" : st.get("proxy_auth", "");
            if (auth == null) auth = "";
            StringBuilder req = new StringBuilder();
            req.append("CONNECT ").append(bracketHost(host)).append(':').append(port).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(bracketHost(host)).append(':').append(port).append("\r\n");
            if (!auth.trim().isEmpty()) {
                String b64 = java.util.Base64.getEncoder().encodeToString(auth.trim().getBytes(StandardCharsets.UTF_8));
                req.append("Proxy-Authorization: Basic ").append(b64).append("\r\n");
            }
            req.append("\r\n");
            OutputStream os = s.getOutputStream();
            os.write(req.toString().getBytes(StandardCharsets.US_ASCII));
            os.flush();
            String head = readSmallHttpHead(s.getInputStream());
            int sp = head.indexOf(' ');
            int code = -1;
            if (sp >= 0) {
                int sp2 = head.indexOf(' ', sp + 1);
                String cs = sp2 > sp ? head.substring(sp + 1, sp2) : head.substring(sp + 1).trim();
                try { code = Integer.parseInt(cs.trim()); } catch (Exception ignored) {}
            }
            if (code != 200) throw new IOException("প্রক্সি সংযোগ ব্যর্থ: HTTP " + code);
            s.setSoTimeout(0);
            return s;
        } catch (IOException e) {
            try { s.close(); } catch (Exception ignored) {}
            throw e;
        }
    }

    // ------------------------------------------------------------ stream body helpers

    private static final class LimitedInputStream extends InputStream {
        private final InputStream in;
        private long left;
        LimitedInputStream(InputStream in, long left) { this.in = in; this.left = left; }
        @Override public int read() throws IOException {
            if (left <= 0) return -1;
            int b = in.read();
            if (b >= 0) left--;
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (left <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }

    private static final class ChunkedInputStream extends InputStream {
        private final InputStream in;
        private long remaining = 0;
        private boolean eof = false;
        private boolean afterChunk = false;

        ChunkedInputStream(InputStream in) { this.in = in; }

        private String line() throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int c;
            while ((c = in.read()) != -1) {
                if (c == '\n') break;
                if (c != '\r') b.write(c);
                if (b.size() > 1024) throw new IOException("chunk header too long");
            }
            if (c == -1 && b.size() == 0) return null;
            return new String(b.toByteArray(), StandardCharsets.US_ASCII);
        }

        private void nextChunk() throws IOException {
            String l = line();
            if (l == null) { eof = true; return; }
            int semi = l.indexOf(';');
            if (semi >= 0) l = l.substring(0, semi);
            l = l.trim();
            if (l.isEmpty()) { // tolerate a stray empty line before the next size
                l = line();
                if (l == null) { eof = true; return; }
            }
            long sz;
            try { sz = Long.parseLong(l, 16); } catch (Exception e) { throw new IOException("bad chunk size"); }
            if (sz == 0) {
                while (true) {
                    String t = line();
                    if (t == null || t.isEmpty()) break;
                }
                eof = true;
            } else {
                remaining = sz;
                afterChunk = false;
            }
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xff);
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (eof) return -1;
            if (remaining == 0) {
                if (afterChunk) {
                    int c = in.read();
                    if (c == '\r') c = in.read();
                    afterChunk = false;
                }
                nextChunk();
                if (eof) return -1;
            }
            int toRead = (int) Math.min(len, remaining);
            int n = in.read(b, off, toRead);
            if (n == -1) throw new EOFException("chunk eof");
            remaining -= n;
            if (remaining == 0) afterChunk = true;
            return n;
        }
    }

    private static String readHttpLine(InputStream in, int maxLen) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > maxLen) throw new IOException("HTTP line too long");
        }
        if (c == -1 && b.size() == 0) return null;
        return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static void readHeaders(InputStream in, Map<String, String> out) throws IOException {
        while (true) {
            String line = readHttpLine(in, 8192);
            if (line == null || line.isEmpty()) break;
            int c = line.indexOf(':');
            if (c > 0) out.put(line.substring(0, c).trim().toLowerCase(), line.substring(c + 1).trim());
        }
    }

    private static String rawHttpsGetByIp(String ip, String sniHost, String path, int timeoutMs) throws IOException {
        Socket plain = new Socket();
        try {
            plain.connect(new InetSocketAddress(InetAddress.getByName(ip), 443), timeoutMs);
            plain.setSoTimeout(timeoutMs);
            SSLSocket s = tlsWrap(plain, sniHost, 443, timeoutMs);
            try {
                OutputStream os = s.getOutputStream();
                String req = "GET " + path + " HTTP/1.1\r\n"
                        + "Host: " + sniHost + "\r\n"
                        + "Accept: application/dns-json\r\n"
                        + "Connection: close\r\n\r\n";
                os.write(req.getBytes(StandardCharsets.US_ASCII));
                os.flush();
                InputStream bin = new BufferedInputStream(s.getInputStream(), 4096);
                String status = readHttpLine(bin, 2048);
                if (status == null) return "";
                Map<String, String> rh = new java.util.HashMap<>();
                readHeaders(bin, rh);
                boolean chunked = false;
                String te = rh.get("transfer-encoding");
                if (te != null && te.toLowerCase().contains("chunked")) chunked = true;
                long clen = -1;
                String cl = rh.get("content-length");
                if (!chunked && cl != null) {
                    try { clen = Long.parseLong(cl.trim()); } catch (Exception ignored) {}
                }
                InputStream bodyIn = chunked ? new ChunkedInputStream(bin)
                        : (clen >= 0 ? new LimitedInputStream(bin, clen) : bin);
                byte[] buf = new byte[4096];
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                int n;
                try {
                    while ((n = bodyIn.read(buf)) != -1 && bos.size() < 65536) bos.write(buf, 0, n);
                } catch (SocketTimeoutException | EOFException ignored) {
                    // Server answered but closed/held connection: keep bytes read so far.
                }
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            } finally {
                try { s.close(); } catch (Exception ignored) {}
            }
        } finally {
            try { plain.close(); } catch (Exception ignored) {}
        }
    }

    /** Compute RFC 6455 Sec-WebSocket-Accept for verifying WebSocket upgrade responses. */
    public static String computeWsAcceptKey(String wsKey) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
            return java.util.Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------ HTTP client

    public static final class HttpStream implements Closeable {
        public final int code;
        public final InputStream in;
        private final Socket socket;
        private final AtomicReference<Socket> tracker;

        HttpStream(int code, InputStream in, Socket socket, AtomicReference<Socket> tracker) {
            this.code = code;
            this.in = in;
            this.socket = socket;
            this.tracker = tracker;
        }

        public String readErrorBody() {
            try {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1 && bos.size() < 1024 * 1024) bos.write(buf, 0, n);
                return bos.toString("UTF-8");
            } catch (Exception e) {
                return "";
            }
        }

        @Override
        public void close() {
            try { in.close(); } catch (Exception ignored) {}
            try { socket.close(); } catch (Exception ignored) {}
            if (tracker != null && socket != null) tracker.compareAndSet(socket, null);
        }
    }

    private static int parseStatusCode(String statusLine) throws IOException {
        String[] toks = statusLine.trim().split("\\s+");
        for (int i = 0; i < toks.length; i++) {
            if (toks[i].startsWith("HTTP/")) {
                if (i + 1 < toks.length) {
                    try { return Integer.parseInt(toks[i + 1]); } catch (Exception ignored) {}
                }
            }
        }
        try { return Integer.parseInt(toks[0]); } catch (Exception ignored) {}
        throw new IOException("HTTP উত্তর বুঝিনি");
    }

    /** Opens a request and returns status + body stream. Caller must close the stream. */
    public static HttpStream open(Store st, String method, String urlStr, Map<String, String> headers, byte[] body,
                                  int connectTimeoutMs, int readTimeoutMs,
                                  AtomicReference<Socket> tracker, Abort abort) throws IOException {
        if (abort == null) abort = NONE;
        URL url;
        try {
            url = new URL(urlStr);
        } catch (MalformedURLException e) {
            throw new IOException("ঠিকানা ভুল");
        }
        String scheme = url.getProtocol();
        boolean tls = "https".equalsIgnoreCase(scheme);
        String host = url.getHost();
        int port = url.getPort() > 0 ? url.getPort() : (tls ? 443 : 80);
        String pathQ = url.getFile();
        if (pathQ == null || pathQ.isEmpty()) pathQ = "/";
        if (abort.aborted()) throw new IOException("stale");

        Socket raw = null;
        Socket sock = null;
        try {
            // For plain http via proxy we still tunnel (works for HTTP proxies supporting CONNECT).
            raw = connectTunnel(st, host, port, Math.max(2500, connectTimeoutMs), abort);
            if (abort.aborted()) throw new IOException("stale");
            if (tracker != null) tracker.set(raw);
            if (tls) {
                sock = tlsWrap(raw, host, port, Math.max(1500, readTimeoutMs));
                if (tracker != null) tracker.set(sock);
            } else {
                sock = raw;
                sock.setSoTimeout(Math.max(1500, readTimeoutMs));
            }
            OutputStream os = sock.getOutputStream();
            StringBuilder h = new StringBuilder();
            h.append(method).append(' ').append(pathQ).append(" HTTP/1.1\r\n");
            boolean defaultPort = (tls && port == 443) || (!tls && port == 80);
            h.append("Host: ").append(bracketHost(host)).append(defaultPort ? "" : ":" + port).append("\r\n");
            h.append("Connection: close\r\n");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) continue;
                    String k = e.getKey();
                    if (k.equalsIgnoreCase("Host") || k.equalsIgnoreCase("Connection") || k.equalsIgnoreCase("Content-Length")) continue;
                    h.append(k).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            if (body != null) h.append("Content-Length: ").append(body.length).append("\r\n");
            h.append("\r\n");
            os.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (body != null && body.length > 0) os.write(body);
            os.flush();
            if (abort.aborted()) throw new IOException("stale");

            InputStream bin = new BufferedInputStream(sock.getInputStream(), 16384);
            String status = readHttpLine(bin, 4096);
            if (status == null) throw new EOFException("empty response");
            int code = parseStatusCode(status);
            Map<String, String> rh = new java.util.HashMap<>();
            readHeaders(bin, rh);
            while (code == 100) {
                String s2 = readHttpLine(bin, 4096);
                if (s2 == null) throw new EOFException("empty response");
                code = parseStatusCode(s2);
                rh.clear();
                readHeaders(bin, rh);
            }
            boolean chunked = false;
            String te = rh.get("transfer-encoding");
            if (te != null && te.toLowerCase().contains("chunked")) chunked = true;
            long clen = -1;
            String cl = rh.get("content-length");
            if (!chunked && cl != null) {
                try { clen = Long.parseLong(cl.trim()); } catch (Exception ignored) {}
            }
            InputStream bodyIn;
            if (code == 204 || code == 304 || code < 200) {
                bodyIn = new ByteArrayInputStream(new byte[0]);
            } else if (chunked) {
                bodyIn = new ChunkedInputStream(bin);
            } else if (clen >= 0) {
                bodyIn = new LimitedInputStream(bin, clen);
            } else {
                bodyIn = bin;
            }
            return new HttpStream(code, bodyIn, sock, tracker);
        } catch (IOException e) {
            if (sock != null) { try { sock.close(); } catch (Exception ignored) {} }
            else if (raw != null) { try { raw.close(); } catch (Exception ignored) {} }
            if (tracker != null && (sock != null || raw != null)) tracker.compareAndSet(sock != null ? sock : raw, null);
            throw e;
        }
    }

    public static Resp request(Store st, String method, String urlStr, Map<String, String> headers, byte[] body,
                               int connectTimeoutMs, int readTimeoutMs,
                               AtomicReference<Socket> tracker, Abort abort) throws IOException {
        HttpStream hs = open(st, method, urlStr, headers, body, connectTimeoutMs, readTimeoutMs, tracker, abort);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            InputStream in = hs.in;
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
                if (bos.size() > 16 * 1024 * 1024) throw new IOException("উত্তর অনেক বড়");
            }
            return new Resp(hs.code, bos.toString("UTF-8"));
        } finally {
            hs.close();
        }
    }

    public static void abort(AtomicReference<Socket> tracker) {
        if (tracker == null) return;
        Socket s = tracker.getAndSet(null);
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    /** Friendly classification used for status messages and smarter retries. */
    public static boolean isQuotaOrBusy(String msg) {
        if (msg == null) return false;
        String m = msg.toLowerCase();
        return m.contains("429") || m.contains("quota") || m.contains("resource_exhausted")
                || m.contains("503") || m.contains("high demand") || m.contains("unavailable")
                || m.contains("overloaded");
    }

    public static boolean isLocationBlocked(String msg) {
        if (msg == null) return false;
        String m = msg.toLowerCase();
        return m.contains("location is not supported") || m.contains("location is not available")
                || m.contains("unsupported country") || m.contains("failed_precondition");
    }

    public static boolean isAuthError(String msg) {
        if (msg == null) return false;
        String m = msg.toLowerCase();
        return m.contains("api_key_invalid") || m.contains("api key not valid") || m.contains("api key expired")
                || m.contains("401") || (m.contains("403") && m.contains("permission"));
    }

    public static boolean isNetworkError(Throwable e) {
        if (e == null) return false;
        if (e instanceof UnknownHostException || e instanceof ConnectException
                || e instanceof SocketTimeoutException || e instanceof NoRouteToHostException
                || e instanceof SSLException || e instanceof EOFException) return true;
        String name = e.getClass().getName();
        if (name.contains("SSL") || name.contains("UnknownHost") || name.contains("Connect")
                || name.contains("Timeout") || name.contains("NoRouteToHost")) return true;
        String m = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        return m.contains("failed to connect") || m.contains("timed out") || m.contains("timeout")
                || m.contains("network is unreachable") || m.contains("connection reset")
                || m.contains("connection refused") || m.contains("broken pipe")
                || m.contains("connection closed") || m.contains("closed during setup")
                || m.contains("ws eof") || m.contains("handshake") || m.contains("dns")
                || m.contains("সংযোগ হয়নি") || m.contains("empty response");
    }
}
