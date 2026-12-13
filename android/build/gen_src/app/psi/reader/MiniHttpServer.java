package app.psi.reader;
import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight zero-dependency HTTP/1.1 server built purely on java.net.ServerSocket
 * so the exact same server code runs on both Desktop JDK 21 and Android ART (API 26+).
 */
public final class MiniHttpServer {
    @FunctionalInterface
    public interface Handler {
        void handle(HttpContext ctx) throws Exception;
    }

    public static final class HttpContext {
        private final String method;
        private final String path;
        private final String rawQuery;
        private final Map<String, String> reqHeaders;
        private final byte[] bodyBytes;
        private final OutputStream out;
        private final boolean clientKeepAlive;
        private final Map<String, String> resHeaders = new LinkedHashMap<>();
        private boolean headersSent = false;
        private boolean forceClose = false;

        HttpContext(String method, String path, String rawQuery, Map<String, String> reqHeaders, byte[] bodyBytes, OutputStream out, boolean clientKeepAlive) {
            this.method = method;
            this.path = path;
            this.rawQuery = rawQuery;
            this.reqHeaders = reqHeaders;
            this.bodyBytes = bodyBytes;
            this.out = out;
            this.clientKeepAlive = clientKeepAlive;
        }

        public String method() { return method; }
        public String path() { return path; }
        public String rawQuery() { return rawQuery; }

        public String header(String name) {
            if (name == null) return null;
            return reqHeaders.get(name.toLowerCase(Locale.ROOT));
        }

        public String bodyString() {
            return new String(bodyBytes, StandardCharsets.UTF_8);
        }

        public void setHeader(String name, String value) {
            resHeaders.put(name, value);
        }

        public void sendBytes(int status, String contentType, byte[] data) throws IOException {
            if (headersSent) return;
            headersSent = true;
            if (contentType != null) resHeaders.put("Content-Type", contentType);
            resHeaders.put("Content-Length", String.valueOf(data.length));
            applyConnectionHeader(true);
            writeHeaderBlock(status);
            if (data.length > 0 && !"HEAD".equalsIgnoreCase(method)) {
                out.write(data);
            }
            out.flush();
        }

        public void sendEmpty(int status) throws IOException {
            if (headersSent) return;
            headersSent = true;
            resHeaders.put("Content-Length", "0");
            applyConnectionHeader(true);
            writeHeaderBlock(status);
            out.flush();
        }

        public void sendStream(int status, long contentLength, InputStream in) throws IOException {
            if (headersSent) return;
            headersSent = true;
            boolean canKeepAlive = contentLength >= 0;
            if (contentLength >= 0) {
                resHeaders.put("Content-Length", String.valueOf(contentLength));
            }
            applyConnectionHeader(canKeepAlive);
            writeHeaderBlock(status);
            long written = 0;
            if (!"HEAD".equalsIgnoreCase(method)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    written += n;
                }
                if (contentLength >= 0 && written != contentLength) {
                    forceClose = true;
                }
            }
            out.flush();
        }

        private void applyConnectionHeader(boolean canKeepAlive) {
            if (clientKeepAlive && canKeepAlive && !forceClose) {
                resHeaders.put("Connection", "keep-alive");
                resHeaders.put("Keep-Alive", "timeout=30, max=200");
            } else {
                forceClose = true;
                resHeaders.put("Connection", "close");
            }
        }

        private void writeHeaderBlock(int status) throws IOException {
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status)).append("\r\n");
            for (Map.Entry<String, String> e : resHeaders.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            sb.append("\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        }

        private static String reasonPhrase(int code) {
            return switch (code) {
                case 200 -> "OK";
                case 204 -> "No Content";
                case 206 -> "Partial Content";
                case 400 -> "Bad Request";
                case 403 -> "Forbidden";
                case 404 -> "Not Found";
                case 405 -> "Method Not Allowed";
                case 500 -> "Internal Server Error";
                case 502 -> "Bad Gateway";
                default -> "Status";
            };
        }
    }

    private final ServerSocket serverSocket;
    private final Handler apiHandler;
    private final Handler staticHandler;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean running = true;

    public MiniHttpServer(String host, int port, Handler apiHandler, Handler staticHandler) throws IOException {
        this.serverSocket = new ServerSocket(port, 64, InetAddress.getByName(host));
        this.apiHandler = apiHandler;
        this.staticHandler = staticHandler;
    }

    public int getPort() {
        return serverSocket.getLocalPort();
    }

    public boolean isRunning() {
        return running && !serverSocket.isClosed();
    }

    public void start() {
        Thread acceptThread = new Thread(() -> {
            while (running && !serverSocket.isClosed()) {
                try {
                    Socket sock = serverSocket.accept();
                    pool.submit(() -> handleSocket(sock));
                } catch (IOException ignored) {
                    if (!running) break;
                }
            }
        }, "psi-http-accept");
        acceptThread.setDaemon(false);
        acceptThread.start();
    }

    public void stop() {
        running = false;
        try { serverSocket.close(); } catch (IOException ignored) {}
        pool.shutdownNow();
    }

    private void handleSocket(Socket sock) {
        try (sock) {
            sock.setSoTimeout(30000);
            sock.setTcpNoDelay(true);
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream(), 16384);
            OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 16384);

            for (int reqCount = 0; reqCount < 200 && running && !sock.isClosed(); reqCount++) {
                String requestLine = readAsciiLine(in);
                if (requestLine == null) break;
                if (requestLine.isEmpty()) {
                    requestLine = readAsciiLine(in);
                    if (requestLine == null || requestLine.isEmpty()) break;
                }
                String[] parts = requestLine.split(" ");
                if (parts.length < 2) break;
                String method = parts[0].toUpperCase(Locale.ROOT);
                String target = parts[1];
                String httpVer = parts.length >= 3 ? parts[2].toUpperCase(Locale.ROOT) : "HTTP/1.1";

                int qIdx = target.indexOf('?');
                String path = qIdx >= 0 ? target.substring(0, qIdx) : target;
                String rawQuery = qIdx >= 0 ? target.substring(qIdx + 1) : "";

                Map<String, String> headers = new HashMap<>();
                String line;
                while ((line = readAsciiLine(in)) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
                    }
                }

                int contentLength = 0;
                String cl = headers.get("content-length");
                if (cl != null) {
                    try { contentLength = Math.min(4 * 1024 * 1024, Math.max(0, Integer.parseInt(cl))); }
                    catch (NumberFormatException ignored) {}
                }
                byte[] body = contentLength > 0 ? readExact(in, contentLength) : new byte[0];

                String reqConn = headers.getOrDefault("connection", "");
                boolean keepAlive = httpVer.endsWith("1.1")
                    ? !"close".equalsIgnoreCase(reqConn)
                    : "keep-alive".equalsIgnoreCase(reqConn);

                HttpContext ctx = new HttpContext(method, path, rawQuery, headers, body, out, keepAlive);
                try {
                    if (path.startsWith("/api/")) {
                        apiHandler.handle(ctx);
                    } else {
                        staticHandler.handle(ctx);
                    }
                } catch (Exception e) {
                    ctx.forceClose = true;
                    if (!ctx.headersSent) {
                        byte[] err = Json.stringify(Map.of("error", e.getMessage() != null ? e.getMessage() : e.toString())).getBytes(StandardCharsets.UTF_8);
                        ctx.setHeader("Access-Control-Allow-Origin", "*");
                        ctx.setHeader("Connection", "close");
                        ctx.sendBytes(500, "application/json; charset=utf-8", err);
                    }
                    break;
                }
                if (ctx.forceClose || !ctx.headersSent) break;
            }
        } catch (Exception ignored) {}
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > 16384) break;
        }
        if (b == -1 && buf.size() == 0) return null;
        return buf.toString(StandardCharsets.US_ASCII);
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) break;
            off += n;
        }
        return off == len ? buf : Arrays.copyOf(buf, off);
    }
}
