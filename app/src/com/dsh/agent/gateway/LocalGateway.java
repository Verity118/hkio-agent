package com.dsh.agent.gateway;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Json;
import com.dsh.agent.core.Log;
import com.dsh.agent.core.Util;
import com.dsh.agent.llm.ChatClient;
import com.dsh.agent.llm.LlmFactory;
import com.dsh.agent.llm.Message;
import com.dsh.agent.llm.ModelConfig;
import com.dsh.agent.llm.ModelStore;
import com.dsh.agent.llm.Tool;
import com.dsh.agent.llm.ToolCall;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地 OpenAI 兼容网关：手写 HTTP/1.1，不依赖任何第三方库。
 *
 * <p>其他软件把 Base URL 指向 {@code http://127.0.0.1:<port>/v1} 即可使用本应用的模型。</p>
 */
public final class LocalGateway {

    private static final String TAG = "LocalGateway";
    private static final int MAX_HEAD = 64 * 1024;
    private static final int MAX_BODY = 8 * 1024 * 1024;
    private static final int LOG_MAX = 200;
    private static final long REQ_TIMEOUT_MS = 120000L;
    private static final String ALIAS = "hkio-agent";

    public interface StateCb { void onState(boolean running, int port, String err); }

    private static volatile ServerSocket sServer;
    private static volatile boolean sRunning = false;
    private static volatile int sPort = 0;
    private static volatile String sLastError = "";
    private static volatile GatewayConfig sCfg;

    private static final AtomicInteger sRequests = new AtomicInteger();
    private static final List<String> sLogs = new CopyOnWriteArrayList<String>();
    private static final List<Socket> sClients = new CopyOnWriteArrayList<Socket>();
    private static final List<ChatClient> sActive = new CopyOnWriteArrayList<ChatClient>();

    private LocalGateway() {}

    // ------------------------------------------------------------------ 状态

    public static boolean isRunning() { return sRunning; }

    public static int port() { return sPort; }

    public static String lastError() { return sLastError == null ? "" : sLastError; }

    public static int requestCount() { return sRequests.get(); }

    public static String logs() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < sLogs.size(); i++) {
            if (i > 0) b.append('\n');
            b.append(sLogs.get(i));
        }
        return b.toString();
    }

    public static void clearLogs() { sLogs.clear(); }

    // ------------------------------------------------------------------ 启停

    public static void start(final GatewayConfig cfg, final StateCb cb) {
        if (cfg == null) {
            notifyState(cb, false, 0, "配置为空");
            return;
        }
        sCfg = cfg;
        App.io().execute(new Runnable() {
            public void run() {
                try {
                    stop();
                    cfg.normalizePort();
                    if (cfg.apiKey == null || cfg.apiKey.isEmpty()) cfg.ensureKey();

                    ServerSocket ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    InetAddress addr = InetAddress.getByName(cfg.bindHost());
                    ss.bind(new InetSocketAddress(addr, cfg.port), 64);
                    sServer = ss;
                    sPort = cfg.port;
                    sRunning = true;
                    sLastError = "";
                    log("网关已启动 " + cfg.summary());

                    Thread t = new Thread(new Runnable() {
                        public void run() { acceptLoop(ss); }
                    }, "dsh-gw-accept");
                    t.setDaemon(true);
                    t.start();

                    notifyState(cb, true, cfg.port, null);
                } catch (Throwable e) {
                    sRunning = false;
                    sLastError = describe(e);
                    log("启动失败: " + sLastError);
                    Log.e(TAG, "start failed", e);
                    notifyState(cb, false, cfg.port, sLastError);
                }
            }
        });
    }

    public static void stop() {
        sRunning = false;
        ServerSocket ss = sServer;
        sServer = null;
        if (ss != null) {
            try { ss.close(); } catch (Throwable ignored) {}
        }
        for (Socket s : sClients) {
            try { s.close(); } catch (Throwable ignored) {}
        }
        sClients.clear();
        for (ChatClient c : sActive) {
            try { c.cancel(); } catch (Throwable ignored) {}
        }
        sActive.clear();
    }

    private static void acceptLoop(ServerSocket ss) {
        while (sRunning && !ss.isClosed()) {
            Socket sock = null;
            try {
                sock = ss.accept();
            } catch (Throwable e) {
                if (!sRunning || ss.isClosed()) break;
                log("accept 异常: " + describe(e));
                continue;
            }
            final Socket s = sock;
            sClients.add(s);
            App.io().execute(new Runnable() {
                public void run() { handle(s); }
            });
        }
    }

    // ------------------------------------------------------------------ 连接处理

    private static void handle(Socket sock) {
        long begin = System.currentTimeMillis();
        String method = "-", path = "-", model = "-";
        int status = 500;
        String proto = "openai";
        InputStream in = null;
        OutputStream out = null;
        try {
            sock.setSoTimeout((int) REQ_TIMEOUT_MS);
            in = new BufferedInputStream(sock.getInputStream());
            out = new BufferedOutputStream(sock.getOutputStream());

            String[] first = new String[1];
            Map<String, String> headers = readHead(in, first);
            if (first[0] == null) {
                writeJson(out, 400, errorBody("bad request line", "invalid_request_error"));
                status = 400;
                return;
            }
            String[] parts = first[0].split(" ");
            if (parts.length < 2) {
                writeJson(out, 400, errorBody("bad request line", "invalid_request_error"));
                status = 400;
                return;
            }
            method = parts[0].toUpperCase();
            path = parts[1];
            String pathOnly = path;
            String rawQuery = "";
            int q = pathOnly.indexOf('?');
            if (q >= 0) {
                rawQuery = pathOnly.substring(q + 1);
                pathOnly = pathOnly.substring(0, q);
            }
            pathOnly = pathOnly.replace("%3A", ":").replace("%3a", ":");
            if (pathOnly.length() > 1 && pathOnly.endsWith("/")) {
                pathOnly = pathOnly.substring(0, pathOnly.length() - 1);
            }
            if (isGeminiPath(pathOnly)) proto = "gemini";
            else if (isAnthropicPath(pathOnly)) proto = "anthropic";
            else if (isResponsesPath(pathOnly)) proto = "responses";

            // CORS 预检
            if ("OPTIONS".equals(method)) {
                writeSimple(out, 204, "text/plain", new byte[0], cors());
                status = 204;
                return;
            }

            // 鉴权（Gemini 客户端还可能把 Key 放在 x-goog-api-key 头或 ?key= 查询参数里）
            if (!authorized(headers, rawQuery)) {
                writeProtoError(out, 401, "invalid api key", "invalid_request_error", proto, cors());
                status = 401;
                log(method + " " + pathOnly + " 401");
                return;
            }

            byte[] body = readBody(in, headers);
            sRequests.incrementAndGet();

            if ("/health".equals(pathOnly) && "GET".equals(method)) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("ok", Boolean.TRUE);
                m.put("app", "Hkio Agent");
                m.put("models", Integer.valueOf(safeModelCount()));
                writeJson(out, 200, Json.write(m), cors());
                status = 200;
            } else if ("GET".equals(method) && isModelsPath(pathOnly)) {
                boolean anthropic = isAnthropicModelsPath(pathOnly, headers);
                writeJson(out, 200, Json.write(anthropic ? anthropicModelsBody() : modelsBody()), cors());
                status = 200;
            } else if ("/v1/chat/completions".equals(pathOnly) && "POST".equals(method)) {
                model = chat(pathOnly, body, out);
                status = 200;
            } else if ("/v1/completions".equals(pathOnly) && "POST".equals(method)) {
                model = completion(pathOnly, body, out);
                status = 200;
            } else if ("GET".equals(method) && "/v1beta/models".equals(pathOnly)) {
                writeJson(out, 200, Json.write(geminiModelsBody()), cors());
                status = 200;
            } else if ("POST".equals(method) && isGeminiGeneratePath(pathOnly)) {
                model = geminiGenerate(pathOnly, rawQuery, body, out);
                status = 200;
            } else if ("POST".equals(method) && isGeminiCountTokensPath(pathOnly)) {
                writeJson(out, 200, Json.write(geminiCountTokens(body)), cors());
                status = 200;
            } else if ("POST".equals(method) && isResponsesPath(pathOnly)) {
                model = responses(pathOnly, body, out);
                status = 200;
            } else if ("POST".equals(method) && isAnthropicCountTokensPath(pathOnly)) {
                writeJson(out, 200, Json.write(anthropicCountTokens(body)), cors());
                status = 200;
            } else if ("POST".equals(method) && isAnthropicMessagesPath(pathOnly)) {
                model = anthropicMessages(pathOnly, body, out);
                status = 200;
            } else {
                writeProtoError(out, 404, "not found: " + pathOnly, "invalid_request_error", proto, cors());
                status = 404;
            }
        } catch (Throwable e) {
            String msg = describe(e);
            int code;
            String type;
            if (e instanceof BadRequest) {
                code = 400; type = "invalid_request_error";
                Log.d(TAG, "客户端请求错误: " + msg);
            } else if (e instanceof GatewayTimeout) {
                code = 504; type = "timeout_error";
                Log.e(TAG, "上游超时", e);
            } else if (e instanceof UpstreamError) {
                code = 500; type = "upstream_error";
                Log.e(TAG, "上游错误", e);
            } else {
                code = 500; type = "server_error";
                Log.e(TAG, "handle failed", e);
            }
            try {
                if (out != null) {
                    writeProtoError(out, code, msg, type, proto, cors());
                }
            } catch (Throwable ignored) {}
            status = code;
        } finally {
            long ms = System.currentTimeMillis() - begin;
            log(method + " " + path + " " + status + " " + ms + "ms model=" + model);
            sClients.remove(sock);
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    // ------------------------------------------------------------------ 路由实现

    private static Map<String, Object> modelsBody() {
        List<Object> data = new ArrayList<Object>();
        long now = System.currentTimeMillis() / 1000L;
        List<ModelConfig> list = safeModels();
        for (int i = 0; i < list.size(); i++) {
            ModelConfig c = list.get(i);
            if (c == null) continue;
            String id = (c.model == null || c.model.isEmpty()) ? c.name : c.model;
            if (id == null || id.isEmpty()) id = "model-" + i;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("object", "model");
            m.put("owned_by", "hkio");
            m.put("created", Long.valueOf(now));
            data.add(m);
        }
        Map<String, Object> alias = new LinkedHashMap<String, Object>();
        alias.put("id", ALIAS);
        alias.put("object", "model");
        alias.put("owned_by", "hkio");
        alias.put("created", Long.valueOf(now));
        data.add(alias);

        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("object", "list");
        root.put("data", data);
        return root;
    }

    // ------------------------------------------------------------------ 路径识别

    private static String stripAnthropicPrefix(String p) {
        if (p == null) return "";
        if (p.startsWith("/v1/anthropic")) return p.substring("/v1/anthropic".length());
        return p;
    }

    private static boolean isAnthropicPath(String p) {
        if (p == null) return false;
        if (p.startsWith("/v1/anthropic")) return true;
        return "/v1/messages".equals(p) || p.startsWith("/v1/messages/")
                || "/messages".equals(p) || p.startsWith("/messages/");
    }

    private static boolean isAnthropicMessagesPath(String p) {
        String x = stripAnthropicPrefix(p);
        return "/v1/messages".equals(x) || "/messages".equals(x);
    }

    private static boolean isAnthropicCountTokensPath(String p) {
        String x = stripAnthropicPrefix(p);
        return "/v1/messages/count_tokens".equals(x) || "/messages/count_tokens".equals(x);
    }

    private static boolean isModelsPath(String p) {
        if ("/v1/models".equals(p) || "/models".equals(p)) return true;
        String x = stripAnthropicPrefix(p);
        return x.length() == 0 || "/".equals(x) || "/v1/models".equals(x) || "/models".equals(x);
    }

    private static boolean isAnthropicModelsPath(String p, Map<String, String> headers) {
        if (p != null && p.startsWith("/v1/anthropic")) return true;
        return headers != null && (headers.containsKey("anthropic-version") || headers.containsKey("x-api-key"));
    }

    private static boolean isResponsesPath(String p) {
        return "/v1/responses".equals(p) || "/responses".equals(p);
    }

    private static String newId(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }

    // ------------------------------------------------------------------ 模型列表（Anthropic 风格）

    private static Map<String, Object> anthropicModelsBody() {
        List<Object> data = new ArrayList<Object>();
        List<ModelConfig> list = safeModels();
        String firstId = null, lastId = null;
        for (int i = 0; i < list.size(); i++) {
            ModelConfig c = list.get(i);
            if (c == null) continue;
            String id = (c.model == null || c.model.isEmpty()) ? c.name : c.model;
            if (id == null || id.isEmpty()) id = "model-" + i;
            String name = (c.name == null || c.name.isEmpty()) ? id : c.name;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("type", "model");
            m.put("id", id);
            m.put("display_name", name);
            m.put("created_at", isoNow());
            data.add(m);
            if (firstId == null) firstId = id;
            lastId = id;
        }
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("data", data);
        root.put("has_more", Boolean.FALSE);
        root.put("first_id", firstId);
        root.put("last_id", lastId);
        return root;
    }

    private static String isoNow() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date());
    }

    // ------------------------------------------------------------------ 协议化错误

    private static void writeProtoError(OutputStream out, int code, String msg, String type,
                                        String proto, Map<String, String> extra) throws IOException {
        if ("gemini".equals(proto)) {
            Map<String, Object> inner = new LinkedHashMap<String, Object>();
            inner.put("code", Integer.valueOf(code));
            inner.put("message", msg == null ? "error" : msg);
            inner.put("status", geminiStatus(code));
            Map<String, Object> root = new LinkedHashMap<String, Object>();
            root.put("error", inner);
            writeJson(out, code, Json.write(root), extra);
            return;
        }
        if ("anthropic".equals(proto)) {
            Map<String, Object> inner = new LinkedHashMap<String, Object>();
            inner.put("type", anthropicErrorType(code));
            inner.put("message", msg == null ? "error" : msg);
            Map<String, Object> root = new LinkedHashMap<String, Object>();
            root.put("type", "error");
            root.put("error", inner);
            writeJson(out, code, Json.write(root), extra);
            return;
        }
        writeJson(out, code, errorBody(msg, type), extra);
    }

    private static String geminiStatus(int code) {
        if (code == 400) return "INVALID_ARGUMENT";
        if (code == 401) return "UNAUTHENTICATED";
        if (code == 403) return "PERMISSION_DENIED";
        if (code == 404) return "NOT_FOUND";
        if (code == 413) return "INVALID_ARGUMENT";
        if (code == 429) return "RESOURCE_EXHAUSTED";
        if (code == 503) return "UNAVAILABLE";
        if (code == 504) return "DEADLINE_EXCEEDED";
        return "INTERNAL";
    }

    private static String anthropicErrorType(int code) {
        if (code == 400) return "invalid_request_error";
        if (code == 401) return "authentication_error";
        if (code == 403) return "permission_error";
        if (code == 404) return "not_found_error";
        if (code == 413) return "request_too_large";
        if (code == 429) return "rate_limit_error";
        if (code == 529) return "overloaded_error";
        return "api_error";
    }

    // ------------------------------------------------------------------ Anthropic Messages

    private static List<Message> parseAnthropicMessages(Map<String, Object> req) {
        List<Message> outM = new ArrayList<Message>();
        Object sys = req.get("system");
        if (sys != null) {
            String s = extractAnthropicText(sys);
            if (s.length() > 0) outM.add(Message.sys(s));
        }
        Object raw = req.get("messages");
        if (!(raw instanceof List)) return outM;
        List<Object> arr = (List<Object>) raw;
        for (int i = 0; i < arr.size(); i++) {
            Object o = arr.get(i);
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) o;
            String role = Json.str(m, "role", "user");
            Object content = m.get("content");
            boolean assistant = "assistant".equals(role);
            if (content instanceof String) {
                String t = (String) content;
                outM.add(assistant ? Message.assistant(t) : Message.user(t));
                continue;
            }
            if (!(content instanceof List)) {
                String t = extractAnthropicText(content);
                outM.add(assistant ? Message.assistant(t) : Message.user(t));
                continue;
            }
            List<Object> blocks = (List<Object>) content;
            if (assistant) {
                StringBuilder text = new StringBuilder();
                List<ToolCall> calls = new ArrayList<ToolCall>();
                for (int j = 0; j < blocks.size(); j++) {
                    Object bo = blocks.get(j);
                    if (!(bo instanceof Map)) continue;
                    Map<String, Object> b = (Map<String, Object>) bo;
                    String type = Json.str(b, "type", "");
                    if ("text".equals(type)) {
                        String t = Json.str(b, "text", "");
                        if (t.length() > 0) {
                            if (text.length() > 0) text.append('\n');
                            text.append(t);
                        }
                    } else if ("tool_use".equals(type)) {
                        Object input = b.get("input");
                        String argsJson = (input == null) ? "{}" : Json.write(input);
                        calls.add(new ToolCall(Json.str(b, "id", ""), Json.str(b, "name", ""), argsJson));
                    }
                }
                if (calls.isEmpty()) outM.add(Message.assistant(text.toString()));
                else outM.add(Message.assistantTools(text.toString(), calls));
            } else {
                StringBuilder text = new StringBuilder();
                String img = "";
                List<Message> toolMsgs = new ArrayList<Message>();
                for (int j = 0; j < blocks.size(); j++) {
                    Object bo = blocks.get(j);
                    if (!(bo instanceof Map)) continue;
                    Map<String, Object> b = (Map<String, Object>) bo;
                    String type = Json.str(b, "type", "");
                    if ("text".equals(type)) {
                        String t = Json.str(b, "text", "");
                        if (t.length() > 0) {
                            if (text.length() > 0) text.append('\n');
                            text.append(t);
                        }
                    } else if ("tool_result".equals(type)) {
                        String tr = extractAnthropicText(b.get("content"));
                        boolean isErr = Json.b(b, "is_error", false);
                        if (isErr && tr.length() > 0) tr = "[tool_error] " + tr;
                        toolMsgs.add(Message.tool(Json.str(b, "tool_use_id", ""), "", tr));
                    } else if ("image".equals(type)) {
                        Object src = b.get("source");
                        if (src instanceof Map) {
                            String data = Json.str((Map<String, Object>) src, "data", "");
                            if (data.length() > 0) img = data;
                        }
                    }
                }
                for (int j = 0; j < toolMsgs.size(); j++) outM.add(toolMsgs.get(j));
                if (text.length() > 0 || img.length() > 0 || toolMsgs.isEmpty()) {
                    Message um = Message.user(text.toString());
                    um.imageBase64 = img;
                    outM.add(um);
                }
            }
        }
        return outM;
    }

    private static String extractAnthropicText(Object content) {
        if (content == null) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) content;
            if ("text".equals(Json.str(m, "type", ""))) return Json.str(m, "text", "");
            return "";
        }
        if (content instanceof List) {
            StringBuilder b = new StringBuilder();
            List<Object> arr = (List<Object>) content;
            for (int i = 0; i < arr.size(); i++) {
                String t = extractAnthropicText(arr.get(i));
                if (t.length() > 0) {
                    if (b.length() > 0) b.append('\n');
                    b.append(t);
                }
            }
            return b.toString();
        }
        return String.valueOf(content);
    }

    private static List<Tool> parseAnthropicTools(Map<String, Object> req) {
        Object raw = req.get("tools");
        if (!(raw instanceof List)) return null;
        List<Object> arr = (List<Object>) raw;
        List<Tool> tools = new ArrayList<Tool>();
        for (int i = 0; i < arr.size(); i++) {
            Object o = arr.get(i);
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) o;
            String name = Json.str(m, "name", "");
            if (name.isEmpty()) continue;
            String desc = Json.str(m, "description", "");
            Object params = m.get("input_schema");
            if (!(params instanceof Map)) params = m.get("parameters");
            Map<String, Object> schema = (params instanceof Map)
                    ? (Map<String, Object>) params : Tool.emptySchema();
            tools.add(new Tool(name, desc, schema));
        }
        return tools.isEmpty() ? null : tools;
    }

    private static Map<String, Object> anthropicMessageObject(String id, String model,
                                                             Message last, String fallbackText) {
        String text = last == null ? fallbackText : last.textOrEmpty();
        boolean hasTool = last != null && last.toolCalls != null && !last.toolCalls.isEmpty();
        List<Object> content = new ArrayList<Object>();
        if (text != null && text.length() > 0) {
            Map<String, Object> t = new LinkedHashMap<String, Object>();
            t.put("type", "text");
            t.put("text", text);
            content.add(t);
        }
        if (hasTool) {
            for (int i = 0; i < last.toolCalls.size(); i++) {
                ToolCall c = last.toolCalls.get(i);
                if (c == null) continue;
                Map<String, Object> tu = new LinkedHashMap<String, Object>();
                tu.put("type", "tool_use");
                tu.put("id", c.id == null || c.id.isEmpty() ? newId("toolu_") : c.id);
                tu.put("name", c.name == null ? "" : c.name);
                Map<String, Object> input = c.args();
                tu.put("input", input);
                content.add(tu);
            }
        }
        if (content.isEmpty()) {
            Map<String, Object> t = new LinkedHashMap<String, Object>();
            t.put("type", "text");
            t.put("text", "");
            content.add(t);
        }
        Map<String, Object> resp = new LinkedHashMap<String, Object>();
        resp.put("id", id);
        resp.put("type", "message");
        resp.put("role", "assistant");
        resp.put("model", model);
        resp.put("content", content);
        resp.put("stop_reason", hasTool ? "tool_use" : "end_turn");
        resp.put("stop_sequence", null);
        resp.put("usage", anthropicUsage());
        return resp;
    }

    private static Map<String, Object> anthropicUsage() {
        Map<String, Object> u = new LinkedHashMap<String, Object>();
        u.put("input_tokens", Integer.valueOf(0));
        u.put("output_tokens", Integer.valueOf(0));
        return u;
    }

    private static void writeAnthropicStreamHead(OutputStream out) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: text/event-stream; charset=utf-8\r\n");
        h.append("Cache-Control: no-cache\r\n");
        h.append("Connection: close\r\n");
        h.append("X-Accel-Buffering: no\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n");
        h.append("Access-Control-Allow-Headers: *\r\n");
        h.append("\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        out.flush();
    }

    private static void anthEvent(OutputStream out, String event, Map<String, Object> fields) throws IOException {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("type", event);
        if (fields != null) m.putAll(fields);
        writeRaw(out, "event: " + event + "\n");
        writeRaw(out, "data: " + Json.write(m) + "\n\n");
        out.flush();
    }

    private static String anthropicMessages(String path, byte[] body, OutputStream out) throws Exception {
        Map<String, Object> req;
        try {
            req = Json.obj(Json.parse(new String(body, "UTF-8")));
        } catch (Throwable t) {
            throw new BadRequest("请求体不是合法 JSON: " + describe(t));
        }

        String modelName = Json.str(req, "model", "");
        ModelConfig cfg = pickModel(modelName);
        if (cfg == null) throw new BadRequest("没有可用的模型配置，请先在应用中添加模型");

        List<Message> msgs = parseAnthropicMessages(req);
        if (msgs.isEmpty()) throw new BadRequest("messages 不能为空");

        List<Tool> tools = parseAnthropicTools(req);
        Object tc = req.get("tool_choice");
        if (tc instanceof Map && "none".equals(Json.str((Map<String, Object>) tc, "type", ""))) tools = null;

        boolean stream = Json.b(req, "stream", false);
        ModelConfig run = cfg.copy();
        double temp = asDouble(req.get("temperature"), run.temperature);
        if (temp >= 0) run.temperature = temp;
        int maxTok = Json.i(req, "max_tokens", 0);
        if (maxTok > 0) run.maxTokens = maxTok;
        GatewayPrompt.apply(msgs);

        String id = newId("msg_");
        String displayModel = (modelName == null || modelName.isEmpty()) ? run.model : modelName;

        ChatClient client = LlmFactory.create(run);
        if (client == null) throw new BadRequest("无法创建模型客户端，请检查模型配置");
        sActive.add(client);

        try {
            if (stream) {
                writeAnthropicStreamHead(out);
                Map<String, Object> startMsg = new LinkedHashMap<String, Object>();
                startMsg.put("id", id);
                startMsg.put("type", "message");
                startMsg.put("role", "assistant");
                startMsg.put("model", displayModel);
                startMsg.put("content", new ArrayList<Object>());
                startMsg.put("stop_reason", null);
                startMsg.put("stop_sequence", null);
                startMsg.put("usage", anthropicUsage());
                Map<String, Object> msFields = new LinkedHashMap<String, Object>();
                msFields.put("message", startMsg);
                anthEvent(out, "message_start", msFields);

                final boolean[] textOpen = new boolean[1];
                Result r;
                try {
                    r = callModel(client, msgs, tools, new DeltaSink() {
                        public void onDelta(String text) throws IOException {
                            if (text == null || text.length() == 0) return;
                            if (!textOpen[0]) {
                                Map<String, Object> cb = new LinkedHashMap<String, Object>();
                                cb.put("type", "text");
                                cb.put("text", "");
                                Map<String, Object> f = new LinkedHashMap<String, Object>();
                                f.put("index", Integer.valueOf(0));
                                f.put("content_block", cb);
                                anthEvent(out, "content_block_start", f);
                                textOpen[0] = true;
                            }
                            Map<String, Object> d = new LinkedHashMap<String, Object>();
                            d.put("type", "text_delta");
                            d.put("text", text);
                            Map<String, Object> f = new LinkedHashMap<String, Object>();
                            f.put("index", Integer.valueOf(0));
                            f.put("delta", d);
                            anthEvent(out, "content_block_delta", f);
                        }
                    });
                } catch (Throwable t) {
                    anthStreamError(out, describe(t));
                    return displayModel;
                }
                Message last = r.message;
                boolean hasTool = last != null && last.toolCalls != null && !last.toolCalls.isEmpty();
                int nextIndex = 0;
                if (textOpen[0]) {
                    Map<String, Object> f = new LinkedHashMap<String, Object>();
                    f.put("index", Integer.valueOf(0));
                    anthEvent(out, "content_block_stop", f);
                    nextIndex = 1;
                }
                if (hasTool) {
                    for (int i = 0; i < last.toolCalls.size(); i++) {
                        ToolCall c = last.toolCalls.get(i);
                        if (c == null) continue;
                        String cid = (c.id == null || c.id.isEmpty()) ? newId("toolu_") : c.id;
                        Map<String, Object> cb = new LinkedHashMap<String, Object>();
                        cb.put("type", "tool_use");
                        cb.put("id", cid);
                        cb.put("name", c.name == null ? "" : c.name);
                        cb.put("input", new LinkedHashMap<String, Object>());
                        Map<String, Object> f = new LinkedHashMap<String, Object>();
                        f.put("index", Integer.valueOf(nextIndex));
                        f.put("content_block", cb);
                        anthEvent(out, "content_block_start", f);
                        String args = c.argumentsJson == null ? "{}" : c.argumentsJson;
                        Map<String, Object> d = new LinkedHashMap<String, Object>();
                        d.put("type", "input_json_delta");
                        d.put("partial_json", args);
                        Map<String, Object> df = new LinkedHashMap<String, Object>();
                        df.put("index", Integer.valueOf(nextIndex));
                        df.put("delta", d);
                        anthEvent(out, "content_block_delta", df);
                        Map<String, Object> sf = new LinkedHashMap<String, Object>();
                        sf.put("index", Integer.valueOf(nextIndex));
                        anthEvent(out, "content_block_stop", sf);
                        nextIndex++;
                    }
                } else if (!textOpen[0]) {
                    Map<String, Object> cb = new LinkedHashMap<String, Object>();
                    cb.put("type", "text");
                    cb.put("text", "");
                    Map<String, Object> f = new LinkedHashMap<String, Object>();
                    f.put("index", Integer.valueOf(0));
                    f.put("content_block", cb);
                    anthEvent(out, "content_block_start", f);
                    Map<String, Object> sf = new LinkedHashMap<String, Object>();
                    sf.put("index", Integer.valueOf(0));
                    anthEvent(out, "content_block_stop", sf);
                }
                Map<String, Object> delta = new LinkedHashMap<String, Object>();
                delta.put("stop_reason", hasTool ? "tool_use" : "end_turn");
                delta.put("stop_sequence", null);
                Map<String, Object> md = new LinkedHashMap<String, Object>();
                md.put("delta", delta);
                md.put("usage", anthropicUsage());
                anthEvent(out, "message_delta", md);
                anthEvent(out, "message_stop", new LinkedHashMap<String, Object>());
            } else {
                Result r = callModel(client, msgs, tools);
                Map<String, Object> resp = anthropicMessageObject(id, displayModel, r.message, r.text);
                writeJson(out, 200, Json.write(resp), cors());
            }
        } finally {
            sActive.remove(client);
        }
        return displayModel;
    }

    private static void anthStreamError(OutputStream out, String msg) throws IOException {
        Map<String, Object> inner = new LinkedHashMap<String, Object>();
        inner.put("type", "api_error");
        inner.put("message", msg == null ? "error" : msg);
        Map<String, Object> fields = new LinkedHashMap<String, Object>();
        fields.put("error", inner);
        try {
            anthEvent(out, "error", fields);
        } catch (Throwable ignored) {}
    }

    private static Map<String, Object> anthropicCountTokens(byte[] body) throws BadRequest {
        Map<String, Object> req;
        try {
            req = Json.obj(Json.parse(new String(body, "UTF-8")));
        } catch (Throwable t) {
            throw new BadRequest("请求体不是合法 JSON: " + describe(t));
        }
        Object rawMsgs = req.get("messages");
        if (!(rawMsgs instanceof List) || ((List<?>) rawMsgs).isEmpty()) {
            throw new BadRequest("messages 不能为空");
        }
        long chars = 0;
        List<Message> msgs = parseAnthropicMessages(req);
        for (int i = 0; i < msgs.size(); i++) {
            Message m = msgs.get(i);
            chars += m == null ? 0 : m.textOrEmpty().length();
        }
        List<Tool> tools = parseAnthropicTools(req);
        if (tools != null) {
            for (int i = 0; i < tools.size(); i++) {
                Tool tt = tools.get(i);
                if (tt == null) continue;
                chars += 30 + (tt.description == null ? 0 : tt.description.length());
                try { chars += Json.write(tt.parameters).length(); } catch (Throwable ignored) {}
            }
        }
        Map<String, Object> resp = new LinkedHashMap<String, Object>();
        resp.put("input_tokens", Integer.valueOf((int) Math.max(1, chars / 4)));
        return resp;
    }

    // ------------------------------------------------------------------ Gemini 兼容（v1beta）

    private static boolean isGeminiPath(String p) {
        if (p == null) return false;
        return p.startsWith("/v1beta") || p.startsWith("/v1beta1")
                || "/v1beta2".equals(p);
    }

    private static boolean isGeminiGeneratePath(String p) {
        String a = geminiAction(p);
        return "generateContent".equals(a) || "streamGenerateContent".equals(a);
    }

    private static boolean isGeminiCountTokensPath(String p) {
        return isGeminiPath(p) && p.endsWith(":countTokens");
    }

    /**
     * 解析 Gemini 出参路径：/v1beta/models/{model}:generateContent
     * 或 /v1beta/models/{model}:streamGenerateContent；返回 action 名（generateContent /
     * streamGenerateContent / countTokens），不是 Gemini 生成路径返回 null。
     */
    private static String geminiAction(String p) {
        if (p == null) return null;
        int idx = p.indexOf(":generateContent");
        if (idx >= 0) return "generateContent";
        idx = p.indexOf(":streamGenerateContent");
        if (idx >= 0) return "streamGenerateContent";
        idx = p.indexOf(":countTokens");
        if (idx >= 0) return "countTokens";
        return null;
    }

    /** 从 /v1beta/models/{model}:xxx 取出 {model}（可能带 models/ 前缀）。 */
    private static String geminiModelOf(String p) {
        if (p == null) return "";
        int i = p.indexOf("/models/");
        String rest = i >= 0 ? p.substring(i + "/models/".length()) : p;
        int c = rest.indexOf(':');
        if (c >= 0) rest = rest.substring(0, c);
        if (rest.startsWith("models/")) rest = rest.substring("models/".length());
        return rest;
    }

    /** GET /v1beta/models：Gemini 格式的模型列表。 */
    private static Map<String, Object> geminiModelsBody() {
        List<Object> models = new ArrayList<Object>();
        List<ModelConfig> list = safeModels();
        for (int i = 0; i < list.size(); i++) {
            ModelConfig c = list.get(i);
            if (c == null) continue;
            String id = (c.model == null || c.model.isEmpty()) ? c.name : c.model;
            if (id == null || id.isEmpty()) id = "model-" + i;
            String name = (c.name == null || c.name.isEmpty()) ? id : c.name;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", "models/" + id);
            m.put("displayName", name);
            m.put("description", "");
            m.put("supportedGenerationMethods",
                    new ArrayList<Object>(java.util.Arrays.asList("generateContent", "streamGenerateContent")));
            models.add(m);
        }
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("models", models);
        return root;
    }

    // ---- 请求解析

    private static String geminiRoleOf(String role) {
        if ("model".equals(role) || "assistant".equals(role)) return "model";
        if ("system".equals(role) || "developer".equals(role)) return "user";
        return "user";
    }

    /** 把 parts 数组里的文本 / 图片提取出来；返回文本，图片引用通过 outImg[0] 回传。 */
    private static String geminiPartsText(Object partsObj, String[] outImg) {
        if (!(partsObj instanceof List)) return "";
        List<Object> parts = (List<Object>) partsObj;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            Object o = parts.get(i);
            if (!(o instanceof Map)) continue;
            Map<String, Object> p = (Map<String, Object>) o;
            String text = Json.str(p, "text", "");
            if (p.containsKey("text")) {
                if (text.length() > 0) {
                    if (b.length() > 0) b.append('\n');
                    b.append(text);
                }
            } else if (p.containsKey("inlineData") || p.containsKey("inline_data")) {
                Object inl = p.containsKey("inlineData") ? p.get("inlineData") : p.get("inline_data");
                if (inl instanceof Map) {
                    String data = Json.str((Map<String, Object>) inl, "data", "");
                    if (outImg != null && data.length() > 0) outImg[0] = data;
                }
            } else if (p.containsKey("functionCall") || p.containsKey("function_call")) {
                // assistant 的工具调用在 geminiMessages 里单独处理
            } else if (p.containsKey("functionResponse") || p.containsKey("function_response")) {
                // user 的工具结果
            }
        }
        return b.toString();
    }

    private static List<Message> parseGeminiMessages(Map<String, Object> req) {
        List<Message> outM = new ArrayList<Message>();
        Object sys = req.get("systemInstruction");
        if (!(sys instanceof Map)) sys = req.get("system_instruction");
        if (sys instanceof Map) {
            String s = geminiPartsText(Json.obj(sys).get("parts"), null);
            if (s.length() > 0) outM.add(Message.sys(s));
        }
        Object raw = req.get("contents");
        if (!(raw instanceof List)) return outM;
        List<Object> contents = (List<Object>) raw;
        for (int i = 0; i < contents.size(); i++) {
            Object o = contents.get(i);
            if (!(o instanceof Map)) continue;
            Map<String, Object> c = (Map<String, Object>) o;
            String role = Json.str(c, "role", "user");
            Object partsObj = c.get("parts");
            if (!(partsObj instanceof List)) continue;
            List<Object> parts = (List<Object>) partsObj;

            boolean isModel = "model".equals(role) || "assistant".equals(role);
            if (isModel) {
                StringBuilder text = new StringBuilder();
                List<ToolCall> calls = new ArrayList<ToolCall>();
                for (int j = 0; j < parts.size(); j++) {
                    Object po = parts.get(j);
                    if (!(po instanceof Map)) continue;
                    Map<String, Object> p = (Map<String, Object>) po;
                    if (p.containsKey("functionCall") || p.containsKey("function_call")) {
                        Object fc = p.containsKey("functionCall") ? p.get("functionCall") : p.get("function_call");
                        if (fc instanceof Map) {
                            Map<String, Object> fcm = (Map<String, Object>) fc;
                            String name = Json.str(fcm, "name", "");
                            Object args = fcm.get("args");
                            String argsJson = args == null ? "{}" : Json.write(args);
                            calls.add(new ToolCall(newId("call_"), name, argsJson));
                        }
                    } else if (p.containsKey("text")) {
                        String t = Json.str(p, "text", "");
                        if (t.length() > 0) {
                            if (text.length() > 0) text.append('\n');
                            text.append(t);
                        }
                    }
                }
                if (calls.isEmpty()) outM.add(Message.assistant(text.toString()));
                else outM.add(Message.assistantTools(text.toString(), calls));
            } else {
                StringBuilder text = new StringBuilder();
                String[] img = new String[1];
                for (int j = 0; j < parts.size(); j++) {
                    Object po = parts.get(j);
                    if (!(po instanceof Map)) continue;
                    Map<String, Object> p = (Map<String, Object>) po;
                    if (p.containsKey("functionResponse") || p.containsKey("function_response")) {
                        Object fr = p.containsKey("functionResponse") ? p.get("functionResponse") : p.get("function_response");
                        if (fr instanceof Map) {
                            Map<String, Object> frm = (Map<String, Object>) fr;
                            String name = Json.str(frm, "name", "");
                            Object resp = frm.get("response");
                            String content = resp == null ? "" : (resp instanceof String
                                    ? (String) resp : Json.write(resp));
                            Message tm = Message.tool(newId("call_"), name, content);
                            outM.add(tm);
                        }
                    } else if (p.containsKey("inlineData") || p.containsKey("inline_data")) {
                        Object inl = p.containsKey("inlineData") ? p.get("inlineData") : p.get("inline_data");
                        if (inl instanceof Map) {
                            String data = Json.str((Map<String, Object>) inl, "data", "");
                            if (data.length() > 0) img[0] = data;
                        }
                    } else {
                        String t = Json.str(p, "text", "");
                        if (t.length() > 0) {
                            if (text.length() > 0) text.append('\n');
                            text.append(t);
                        }
                    }
                }
                if (text.length() > 0 || img[0] != null) {
                    Message um = Message.user(text.toString());
                    if (img[0] != null) um.imageBase64 = img[0];
                    outM.add(um);
                }
            }
        }
        return outM;
    }

    private static List<Tool> parseGeminiTools(Map<String, Object> req) {
        Object raw = req.get("tools");
        if (!(raw instanceof List)) return null;
        List<Object> arr = (List<Object>) raw;
        List<Tool> tools = new ArrayList<Tool>();
        for (int i = 0; i < arr.size(); i++) {
            Object o = arr.get(i);
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) o;
            Object decls = m.get("functionDeclarations");
            if (!(decls instanceof List)) decls = m.get("function_declarations");
            if (!(decls instanceof List)) continue;
            List<Object> dl = (List<Object>) decls;
            for (int j = 0; j < dl.size(); j++) {
                Object d = dl.get(j);
                if (!(d instanceof Map)) continue;
                Map<String, Object> dm = (Map<String, Object>) d;
                String name = Json.str(dm, "name", "");
                if (name.isEmpty()) continue;
                String desc = Json.str(dm, "description", "");
                Object params = dm.get("parameters");
                Map<String, Object> schema = (params instanceof Map)
                        ? (Map<String, Object>) params : Tool.emptySchema();
                tools.add(new Tool(name, desc, schema));
            }
        }
        return tools.isEmpty() ? null : tools;
    }

    // ---- 响应组装

    private static Map<String, Object> geminiUsage() {
        Map<String, Object> u = new LinkedHashMap<String, Object>();
        u.put("promptTokenCount", Integer.valueOf(0));
        u.put("candidatesTokenCount", Integer.valueOf(0));
        u.put("totalTokenCount", Integer.valueOf(0));
        return u;
    }

    private static Map<String, Object> geminiResponse(String model, Message last, String fallbackText) {
        String text = last == null ? fallbackText : last.textOrEmpty();
        boolean hasTool = last != null && last.toolCalls != null && !last.toolCalls.isEmpty();
        List<Object> parts = new ArrayList<Object>();
        if (text != null && text.length() > 0) {
            Map<String, Object> t = new LinkedHashMap<String, Object>();
            t.put("text", text);
            parts.add(t);
        }
        if (hasTool) {
            for (int i = 0; i < last.toolCalls.size(); i++) {
                ToolCall c = last.toolCalls.get(i);
                if (c == null) continue;
                Map<String, Object> fc = new LinkedHashMap<String, Object>();
                fc.put("name", c.name == null ? "" : c.name);
                fc.put("args", c.args());
                Map<String, Object> p = new LinkedHashMap<String, Object>();
                p.put("functionCall", fc);
                parts.add(p);
            }
        }
        if (parts.isEmpty()) {
            Map<String, Object> t = new LinkedHashMap<String, Object>();
            t.put("text", "");
            parts.add(t);
        }
        Map<String, Object> content = new LinkedHashMap<String, Object>();
        content.put("role", "model");
        content.put("parts", parts);

        Map<String, Object> cand = new LinkedHashMap<String, Object>();
        cand.put("content", content);
        cand.put("finishReason", hasTool ? "STOP" : "STOP");
        cand.put("index", Integer.valueOf(0));
        List<Object> cands = new ArrayList<Object>();
        cands.add(cand);

        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("candidates", cands);
        root.put("usageMetadata", geminiUsage());
        root.put("modelVersion", model == null ? "" : model);
        return root;
    }

    private static void writeGeminiStreamHead(OutputStream out) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: text/event-stream; charset=utf-8\r\n");
        h.append("Cache-Control: no-cache\r\n");
        h.append("Connection: close\r\n");
        h.append("X-Accel-Buffering: no\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n");
        h.append("Access-Control-Allow-Headers: *\r\n");
        h.append("\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        out.flush();
    }

    private static void geminiStreamChunk(OutputStream out, String model, String text,
                                         List<ToolCall> calls, String finishReason) throws IOException {
        List<Object> parts = new ArrayList<Object>();
        if (text != null && text.length() > 0) {
            Map<String, Object> t = new LinkedHashMap<String, Object>();
            t.put("text", text);
            parts.add(t);
        }
        if (calls != null && !calls.isEmpty()) {
            for (int i = 0; i < calls.size(); i++) {
                ToolCall c = calls.get(i);
                if (c == null) continue;
                Map<String, Object> fc = new LinkedHashMap<String, Object>();
                fc.put("name", c.name == null ? "" : c.name);
                fc.put("args", c.args());
                Map<String, Object> p = new LinkedHashMap<String, Object>();
                p.put("functionCall", fc);
                parts.add(p);
            }
        }
        if (parts.isEmpty()) {
            Map<String, Object> t = new LinkedHashMap<String, Object>();
            t.put("text", "");
            parts.add(t);
        }
        Map<String, Object> content = new LinkedHashMap<String, Object>();
        content.put("role", "model");
        content.put("parts", parts);
        Map<String, Object> cand = new LinkedHashMap<String, Object>();
        cand.put("content", content);
        cand.put("index", Integer.valueOf(0));
        if (finishReason != null) cand.put("finishReason", finishReason);
        List<Object> cands = new ArrayList<Object>();
        cands.add(cand);

        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("candidates", cands);
        root.put("usageMetadata", geminiUsage());
        if (model != null && model.length() > 0) root.put("modelVersion", model);
        writeRaw(out, "data: " + Json.write(root) + "\n\n");
        out.flush();
    }

    private static Map<String, Object> geminiCountTokens(byte[] body) {
        Map<String, Object> req;
        try {
            req = Json.obj(Json.parse(new String(body, "UTF-8")));
        } catch (Throwable t) {
            req = new LinkedHashMap<String, Object>();
        }
        long chars = 0;
        List<Message> msgs = parseGeminiMessages(req);
        for (int i = 0; i < msgs.size(); i++) {
            Message m = msgs.get(i);
            chars += m == null ? 0 : m.textOrEmpty().length();
        }
        Map<String, Object> resp = new LinkedHashMap<String, Object>();
        resp.put("totalTokens", Integer.valueOf((int) Math.max(1, chars / 4)));
        return resp;
    }

    private static String geminiGenerate(String path, String query, byte[] body, OutputStream out) throws Exception {
        Map<String, Object> req;
        try {
            req = Json.obj(Json.parse(new String(body, "UTF-8")));
        } catch (Throwable t) {
            throw new BadRequest("请求体不是合法 JSON: " + describe(t));
        }
        String action = geminiAction(path);
        if (action == null) action = "generateContent";
        boolean stream = "streamGenerateContent".equals(action)
                || (query != null && query.indexOf("alt=sse") >= 0);

        String modelInPath = geminiModelOf(path);
        List<Message> msgs = parseGeminiMessages(req);
        if (msgs.isEmpty()) throw new BadRequest("contents 不能为空");

        ModelConfig cfg = pickModel(modelInPath);
        if (cfg == null) throw new BadRequest("没有可用的模型配置，请先在应用中添加模型");

        List<Tool> tools = parseGeminiTools(req);

        ModelConfig run = cfg.copy();
        Object genCfg = req.get("generationConfig");
        if (genCfg instanceof Map) {
            Map<String, Object> g = Json.obj(genCfg);
            double temp = asDouble(g.get("temperature"), run.temperature);
            run.temperature = temp;
            int maxOut = Json.i(g, "maxOutputTokens", 0);
            if (maxOut > 0) run.maxTokens = maxOut;
        }
        GatewayPrompt.apply(msgs);

        String displayModel = (modelInPath == null || modelInPath.isEmpty()) ? run.model : modelInPath;

        ChatClient client = LlmFactory.create(run);
        if (client == null) throw new BadRequest("无法创建模型客户端，请检查模型配置");
        sActive.add(client);

        try {
            if (stream) {
                writeGeminiStreamHead(out);
                Result r;
                try {
                    r = callModel(client, msgs, tools, new DeltaSink() {
                        public void onDelta(String text) throws IOException {
                            if (text == null || text.length() == 0) return;
                            geminiStreamChunk(out, displayModel, text, null, null);
                        }
                    });
                } catch (Throwable t) {
                    geminiStreamError(out, describe(t));
                    return displayModel;
                }
                Message last = r.message;
                if (last != null && last.toolCalls != null && !last.toolCalls.isEmpty()) {
                    geminiStreamChunk(out, displayModel, null, last.toolCalls, "STOP");
                } else {
                    geminiStreamChunk(out, displayModel, "", null, "STOP");
                }
                out.flush();
            } else {
                Result r = callModel(client, msgs, tools);
                Map<String, Object> resp = geminiResponse(displayModel, r.message, r.text);
                writeJson(out, 200, Json.write(resp), cors());
            }
        } finally {
            sActive.remove(client);
        }
        return displayModel;
    }

    private static void geminiStreamError(OutputStream out, String msg) throws IOException {
        Map<String, Object> inner = new LinkedHashMap<String, Object>();
        inner.put("code", Integer.valueOf(500));
        inner.put("message", msg == null ? "error" : msg);
        inner.put("status", "INTERNAL");
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("error", inner);
        try {
            writeRaw(out, "data: " + Json.write(root) + "\n\n");
            out.flush();
        } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------------ OpenAI Responses

    private static List<Message> parseResponsesInput(Map<String, Object> req) {
        List<Message> outM = new ArrayList<Message>();
        String instructions = Json.str(req, "instructions", "");
        if (instructions != null && instructions.length() > 0) outM.add(Message.sys(instructions));

        Object raw = req.get("input");
        if (raw instanceof String) {
            String in = ((String) raw).trim();
            if (in.length() > 0) outM.add(Message.user(in));
            return outM;
        }
        if (!(raw instanceof List)) return outM;
        List<Object> arr = (List<Object>) raw;
        for (int i = 0; i < arr.size(); i++) {
            Object o = arr.get(i);
            if (o instanceof String) {
                outM.add(Message.user((String) o));
                continue;
            }
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) o;
            String type = Json.str(m, "type", "");
            if ("function_call".equals(type)) {
                String id = Json.str(m, "call_id", Json.str(m, "id", ""));
                String args = Json.str(m, "arguments", "{}");
                List<ToolCall> calls = new ArrayList<ToolCall>();
                calls.add(new ToolCall(id, Json.str(m, "name", ""), args));
                outM.add(Message.assistantTools("", calls));
            } else if ("function_call_output".equals(type)) {
                String output = extractContent(m.get("output"));
                outM.add(Message.tool(Json.str(m, "call_id", ""), "", output));
            } else if ("message".equals(type) || m.containsKey("role")) {
                String role = Json.str(m, "role", "user");
                String text = extractContent(m.get("content"));
                if ("assistant".equals(role)) outM.add(Message.assistant(text));
                else if ("system".equals(role) || "developer".equals(role)) outM.add(Message.sys(text));
                else outM.add(Message.user(text));
            }
        }
        return outM;
    }

    private static List<Tool> parseResponsesTools(Map<String, Object> req) {
        Object raw = req.get("tools");
        if (!(raw instanceof List)) return null;
        List<Object> arr = (List<Object>) raw;
        List<Tool> tools = new ArrayList<Tool>();
        for (int i = 0; i < arr.size(); i++) {
            Object o = arr.get(i);
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) o;
            Object fn = m.get("function");
            Map<String, Object> fm = (fn instanceof Map) ? (Map<String, Object>) fn : m;
            String name = Json.str(fm, "name", "");
            if (name.isEmpty()) continue;
            String desc = Json.str(fm, "description", "");
            Object params = fm.get("parameters");
            Map<String, Object> schema = (params instanceof Map)
                    ? (Map<String, Object>) params : Tool.emptySchema();
            tools.add(new Tool(name, desc, schema));
        }
        return tools.isEmpty() ? null : tools;
    }

    private static Map<String, Object> responsesUsage() {
        Map<String, Object> u = new LinkedHashMap<String, Object>();
        u.put("input_tokens", Integer.valueOf(0));
        Map<String, Object> inDetails = new LinkedHashMap<String, Object>();
        inDetails.put("cached_tokens", Integer.valueOf(0));
        u.put("input_tokens_details", inDetails);
        u.put("output_tokens", Integer.valueOf(0));
        Map<String, Object> outDetails = new LinkedHashMap<String, Object>();
        outDetails.put("reasoning_tokens", Integer.valueOf(0));
        u.put("output_tokens_details", outDetails);
        u.put("total_tokens", Integer.valueOf(0));
        return u;
    }

    private static Map<String, Object> responsesObject(String id, String model, long created,
                                                       String status, List<Object> output) {
        return responsesObject(id, model, created, status, output, null);
    }

    private static Map<String, Object> responsesObject(String id, String model, long created,
                                                       String status, List<Object> output,
                                                       Map<String, Object> req) {
        Map<String, Object> r = new LinkedHashMap<String, Object>();
        r.put("id", id);
        r.put("object", "response");
        r.put("created_at", Long.valueOf(created));
        r.put("status", status);
        r.put("error", null);
        r.put("incomplete_details", null);
        r.put("instructions", req == null ? null : Json.str(req, "instructions", ""));
        int maxOut = req == null ? 0 : Json.i(req, "max_output_tokens", 0);
        r.put("max_output_tokens", maxOut > 0 ? Integer.valueOf(maxOut) : null);
        r.put("model", model);
        r.put("output", output == null ? new ArrayList<Object>() : output);
        r.put("parallel_tool_calls",
                req == null ? Boolean.TRUE : Boolean.valueOf(Json.b(req, "parallel_tool_calls", true)));
        r.put("previous_response_id", req == null ? null : req.get("previous_response_id"));
        Map<String, Object> reasoning = (req != null && req.get("reasoning") instanceof Map)
                ? Json.obj(req.get("reasoning")) : new LinkedHashMap<String, Object>();
        r.put("reasoning", reasoning);
        r.put("store", req == null ? Boolean.FALSE : Boolean.valueOf(Json.b(req, "store", false)));
        r.put("temperature", Double.valueOf(asDouble(req == null ? null : req.get("temperature"), 1.0)));
        Map<String, Object> textFmt = (req != null && req.get("text") instanceof Map)
                ? Json.obj(req.get("text")) : new LinkedHashMap<String, Object>();
        r.put("text", textFmt);
        Object toolChoice = (req != null && req.get("tool_choice") != null) ? req.get("tool_choice") : "auto";
        r.put("tool_choice", toolChoice);
        Object tools = (req != null && req.get("tools") instanceof List) ? req.get("tools") : new ArrayList<Object>();
        r.put("tools", tools);
        r.put("top_p", Double.valueOf(asDouble(req == null ? null : req.get("top_p"), 1.0)));
        r.put("truncation", req == null ? "disabled" : Json.str(req, "truncation", "disabled"));
        r.put("usage", "completed".equals(status) ? responsesUsage() : null);
        r.put("user", req == null ? null : req.get("user"));
        Map<String, Object> metadata = (req != null && req.get("metadata") instanceof Map)
                ? Json.obj(req.get("metadata")) : new LinkedHashMap<String, Object>();
        r.put("metadata", metadata);
        return r;
    }

    private static Map<String, Object> responsesMessageItem(String itemId, String status, String text) {
        Map<String, Object> item = new LinkedHashMap<String, Object>();
        item.put("id", itemId);
        item.put("type", "message");
        item.put("status", status);
        item.put("role", "assistant");
        List<Object> content = new ArrayList<Object>();
        if ("completed".equals(status)) {
            Map<String, Object> part = new LinkedHashMap<String, Object>();
            part.put("type", "output_text");
            part.put("text", text == null ? "" : text);
            part.put("annotations", new ArrayList<Object>());
            content.add(part);
        }
        item.put("content", content);
        return item;
    }

    private static Map<String, Object> responsesFunctionCallItem(String itemId, String status,
                                                                 ToolCall c, String args) {
        Map<String, Object> item = new LinkedHashMap<String, Object>();
        item.put("id", itemId);
        item.put("type", "function_call");
        item.put("status", status);
        item.put("call_id", c.id == null ? "" : c.id);
        item.put("name", c.name == null ? "" : c.name);
        item.put("arguments", args == null ? "" : args);
        return item;
    }

    private static void responsesEvent(OutputStream out, String type, long seq,
                                       Map<String, Object> fields) throws IOException {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("type", type);
        m.put("sequence_number", Long.valueOf(seq));
        if (fields != null) m.putAll(fields);
        writeRaw(out, "event: " + type + "\n");
        writeRaw(out, "data: " + Json.write(m) + "\n\n");
        out.flush();
    }

    private static void writeResponsesStreamHead(OutputStream out) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: text/event-stream; charset=utf-8\r\n");
        h.append("Cache-Control: no-cache\r\n");
        h.append("Connection: close\r\n");
        h.append("X-Accel-Buffering: no\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n");
        h.append("Access-Control-Allow-Headers: *\r\n");
        h.append("\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        out.flush();
    }

    private static Map<String, Object> responsesOutputTextPart(String text) {
        Map<String, Object> part = new LinkedHashMap<String, Object>();
        part.put("type", "output_text");
        part.put("text", text == null ? "" : text);
        part.put("annotations", new ArrayList<Object>());
        return part;
    }

    private static String responses(String path, byte[] body, OutputStream out) throws Exception {
        Map<String, Object> req;
        try {
            req = Json.obj(Json.parse(new String(body, "UTF-8")));
        } catch (Throwable t) {
            throw new BadRequest("请求体不是合法 JSON: " + describe(t));
        }

        String modelName = Json.str(req, "model", "");
        ModelConfig cfg = pickModel(modelName);
        if (cfg == null) throw new BadRequest("没有可用的模型配置，请先在应用中添加模型");

        List<Message> msgs = parseResponsesInput(req);
        boolean hasInput = false;
        for (int i = 0; i < msgs.size(); i++) {
            if (msgs.get(i) != null && !msgs.get(i).isSystem()) { hasInput = true; break; }
        }
        if (!hasInput) throw new BadRequest("input 不能为空");

        List<Tool> tools = parseResponsesTools(req);
        boolean stream = Json.b(req, "stream", false);
        ModelConfig run = cfg.copy();
        double temp = asDouble(req.get("temperature"), run.temperature);
        run.temperature = temp;
        int maxOut = Json.i(req, "max_output_tokens", 0);
        if (maxOut > 0) run.maxTokens = maxOut;
        GatewayPrompt.apply(msgs);

        String id = newId("resp_");
        long created = System.currentTimeMillis() / 1000L;
        String displayModel = (modelName == null || modelName.isEmpty()) ? run.model : modelName;

        ChatClient client = LlmFactory.create(run);
        if (client == null) throw new BadRequest("无法创建模型客户端，请检查模型配置");
        sActive.add(client);

        try {
            if (stream) {
                writeResponsesStreamHead(out);
                final long[] seq = {0};
                Map<String, Object> createdFields = new LinkedHashMap<String, Object>();
                createdFields.put("response", responsesObject(id, displayModel, created, "in_progress", new ArrayList<Object>(), req));
                responsesEvent(out, "response.created", seq[0]++, createdFields);

                final boolean[] textStarted = new boolean[1];
                final String[] textItemId = new String[1];
                final StringBuilder textBuf = new StringBuilder();
                Result r;
                try {
                    r = callModel(client, msgs, tools, new DeltaSink() {
                        public void onDelta(String text) throws IOException {
                            if (text == null || text.length() == 0) return;
                            if (!textStarted[0]) {
                                textStarted[0] = true;
                                textItemId[0] = newId("msg_");
                                Map<String, Object> added = new LinkedHashMap<String, Object>();
                                added.put("output_index", Integer.valueOf(0));
                                added.put("item", responsesMessageItem(textItemId[0], "in_progress", ""));
                                responsesEvent(out, "response.output_item.added", seq[0]++, added);
                                Map<String, Object> part = new LinkedHashMap<String, Object>();
                                part.put("type", "output_text");
                                part.put("text", "");
                                part.put("annotations", new ArrayList<Object>());
                                Map<String, Object> cpa = new LinkedHashMap<String, Object>();
                                cpa.put("item_id", textItemId[0]);
                                cpa.put("output_index", Integer.valueOf(0));
                                cpa.put("content_index", Integer.valueOf(0));
                                cpa.put("part", part);
                                responsesEvent(out, "response.content_part.added", seq[0]++, cpa);
                            }
                            textBuf.append(text);
                            Map<String, Object> d = new LinkedHashMap<String, Object>();
                            d.put("item_id", textItemId[0]);
                            d.put("output_index", Integer.valueOf(0));
                            d.put("content_index", Integer.valueOf(0));
                            d.put("delta", text);
                            responsesEvent(out, "response.output_text.delta", seq[0]++, d);
                        }
                    });
                } catch (Throwable t) {
                    responsesStreamError(out, seq, describe(t));
                    return displayModel;
                }
                Message last = r.message;
                List<Object> output = new ArrayList<Object>();
                int outIndex = 0;
                if (textStarted[0]) {
                    String full = last != null && last.text != null && last.text.length() > 0
                            ? last.text : textBuf.toString();
                    Map<String, Object> done = new LinkedHashMap<String, Object>();
                    done.put("item_id", textItemId[0]);
                    done.put("output_index", Integer.valueOf(0));
                    done.put("content_index", Integer.valueOf(0));
                    done.put("text", full);
                    responsesEvent(out, "response.output_text.done", seq[0]++, done);
                    Map<String, Object> cpd = new LinkedHashMap<String, Object>();
                    cpd.put("item_id", textItemId[0]);
                    cpd.put("output_index", Integer.valueOf(0));
                    cpd.put("content_index", Integer.valueOf(0));
                    cpd.put("part", responsesOutputTextPart(full));
                    responsesEvent(out, "response.content_part.done", seq[0]++, cpd);
                    Map<String, Object> oid = new LinkedHashMap<String, Object>();
                    oid.put("output_index", Integer.valueOf(0));
                    Map<String, Object> item = responsesMessageItem(textItemId[0], "completed", full);
                    oid.put("item", item);
                    responsesEvent(out, "response.output_item.done", seq[0]++, oid);
                    output.add(item);
                    outIndex = 1;
                }
                if (last != null && last.toolCalls != null && !last.toolCalls.isEmpty()) {
                    for (int i = 0; i < last.toolCalls.size(); i++) {
                        ToolCall c = last.toolCalls.get(i);
                        if (c == null) continue;
                        String itemId = newId("fc_");
                        String args = c.argumentsJson == null ? "{}" : c.argumentsJson;
                        Map<String, Object> added = new LinkedHashMap<String, Object>();
                        added.put("output_index", Integer.valueOf(outIndex));
                        added.put("item", responsesFunctionCallItem(itemId, "in_progress", c, ""));
                        responsesEvent(out, "response.output_item.added", seq[0]++, added);
                        Map<String, Object> ad = new LinkedHashMap<String, Object>();
                        ad.put("item_id", itemId);
                        ad.put("output_index", Integer.valueOf(outIndex));
                        ad.put("delta", args);
                        responsesEvent(out, "response.function_call_arguments.delta", seq[0]++, ad);
                        Map<String, Object> adone = new LinkedHashMap<String, Object>();
                        adone.put("item_id", itemId);
                        adone.put("output_index", Integer.valueOf(outIndex));
                        adone.put("arguments", args);
                        responsesEvent(out, "response.function_call_arguments.done", seq[0]++, adone);
                        Map<String, Object> od = new LinkedHashMap<String, Object>();
                        od.put("output_index", Integer.valueOf(outIndex));
                        Map<String, Object> doneItem = responsesFunctionCallItem(itemId, "completed", c, args);
                        od.put("item", doneItem);
                        responsesEvent(out, "response.output_item.done", seq[0]++, od);
                        output.add(doneItem);
                        outIndex++;
                    }
                }
                if (output.isEmpty()) {
                    String msgId = newId("msg_");
                    Map<String, Object> item = responsesMessageItem(msgId, "completed", "");
                    Map<String, Object> added = new LinkedHashMap<String, Object>();
                    added.put("output_index", Integer.valueOf(0));
                    added.put("item", item);
                    responsesEvent(out, "response.output_item.added", seq[0]++, added);
                    Map<String, Object> od = new LinkedHashMap<String, Object>();
                    od.put("output_index", Integer.valueOf(0));
                    od.put("item", item);
                    responsesEvent(out, "response.output_item.done", seq[0]++, od);
                    output.add(item);
                }
                Map<String, Object> completedFields = new LinkedHashMap<String, Object>();
                completedFields.put("response", responsesObject(id, displayModel, created, "completed", output, req));
                responsesEvent(out, "response.completed", seq[0]++, completedFields);
            } else {
                Result r = callModel(client, msgs, tools);
                Message last = r.message;
                String text = last == null ? r.text : last.textOrEmpty();
                List<Object> output = new ArrayList<Object>();
                if (last != null && last.toolCalls != null && !last.toolCalls.isEmpty()) {
                    String msgText = text;
                    if (msgText != null && msgText.length() > 0) {
                        output.add(responsesMessageItem(newId("msg_"), "completed", msgText));
                    }
                    for (int i = 0; i < last.toolCalls.size(); i++) {
                        ToolCall c = last.toolCalls.get(i);
                        if (c == null) continue;
                        String args = c.argumentsJson == null ? "{}" : c.argumentsJson;
                        output.add(responsesFunctionCallItem(newId("fc_"), "completed", c, args));
                    }
                } else {
                    output.add(responsesMessageItem(newId("msg_"), "completed", text == null ? "" : text));
                }
                writeJson(out, 200, Json.write(responsesObject(id, displayModel, created, "completed", output, req)), cors());
            }
        } finally {
            sActive.remove(client);
        }
        return displayModel;
    }

    private static void responsesStreamError(OutputStream out, long[] seq, String msg) throws IOException {
        Map<String, Object> err = new LinkedHashMap<String, Object>();
        err.put("message", msg == null ? "error" : msg);
        err.put("type", "server_error");
        Map<String, Object> f = new LinkedHashMap<String, Object>();
        f.put("response", err);
        try {
            responsesEvent(out, "error", seq[0]++, f);
        } catch (Throwable ignored) {}
    }

    private static String chat(String path, byte[] body, OutputStream out) throws Exception {
        Map<String, Object> req;
        try {
            req = Json.obj(Json.parse(new String(body, "UTF-8")));
        } catch (Throwable t) {
            throw new BadRequest("请求体不是合法 JSON: " + describe(t));
        }

        String modelName = Json.str(req, "model", "");
        ModelConfig cfg = pickModel(modelName);
        if (cfg == null) throw new BadRequest("没有可用的模型配置，请先在应用中添加模型");

        List<Message> msgs = parseMessages(req);
        if (msgs.isEmpty()) throw new BadRequest("messages 不能为空");

        boolean stream = Json.b(req, "stream", false);
        List<Tool> tools = parseTools(req);

        ModelConfig run = cfg.copy();
        double temp = asDouble(req.get("temperature"), run.temperature);
        run.temperature = temp;
        int maxTok = Json.i(req, "max_tokens", 0);
        if (maxTok <= 0) maxTok = Json.i(req, "max_completion_tokens", 0);
        if (maxTok > 0) run.maxTokens = maxTok;

        GatewayPrompt.apply(msgs);

        String id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        long created = System.currentTimeMillis() / 1000L;
        String displayModel = (modelName == null || modelName.isEmpty()) ? run.model : modelName;

        ChatClient client = LlmFactory.create(run);
        if (client == null) throw new BadRequest("无法创建模型客户端，请检查模型配置");
        sActive.add(client);

        try {
            final Result r;
            final Message last;
            if (stream) {
                // 真正的流式：先发头，然后每个增量立刻转发
                writeStreamHead(out);
                final boolean[] sentRole = new boolean[1];
                final String fid = id, fm = displayModel;
                final long fc = created;
                r = callModel(client, msgs, tools, new DeltaSink() {
                    public void onDelta(String text) throws IOException {
                        writeDelta(out, fid, fc, fm, text, !sentRole[0]);
                        sentRole[0] = true;
                    }
                });
                last = r.message;
                if (last != null && last.toolCalls != null && !last.toolCalls.isEmpty()) {
                    writeChunk(out, id, created, displayModel, null, last.toolCalls, null, !sentRole[0]);
                    sentRole[0] = true;
                }
                writeChunk(out, id, created, displayModel, "", null, "stop", false);
                writeRaw(out, "data: [DONE]\n\n");
                out.flush();
            } else {
                r = callModel(client, msgs, tools);
                last = r.message;
                Map<String, Object> resp = new LinkedHashMap<String, Object>();
                resp.put("id", id);
                resp.put("object", "chat.completion");
                resp.put("created", Long.valueOf(created));
                resp.put("model", displayModel);

                Map<String, Object> msg = new LinkedHashMap<String, Object>();
                msg.put("role", "assistant");
                msg.put("content", last == null ? r.text : last.textOrEmpty());
                if (last != null && last.toolCalls != null && !last.toolCalls.isEmpty()) {
                    msg.put("tool_calls", toolCallsJson(last.toolCalls));
                }
                Map<String, Object> choice = new LinkedHashMap<String, Object>();
                choice.put("index", Integer.valueOf(0));
                choice.put("message", msg);
                choice.put("finish_reason",
                        (last != null && last.toolCalls != null && !last.toolCalls.isEmpty())
                                ? "tool_calls" : "stop");
                List<Object> choices = new ArrayList<Object>();
                choices.add(choice);
                resp.put("choices", choices);
                writeJson(out, 200, Json.write(resp), cors());
            }
        } catch (BadRequest be) {
            if (stream) { writeStreamError(out, be.getMessage()); } else { writeJson(out, 400, errorBody(be.getMessage(), "invalid_request_error"), cors()); }
        } finally {
            sActive.remove(client);
        }
        return displayModel;
    }

    private static String completion(String path, byte[] body, OutputStream out) throws Exception {
        Map<String, Object> req;
        try {
            req = Json.obj(Json.parse(new String(body, "UTF-8")));
        } catch (Throwable t) {
            throw new BadRequest("请求体不是合法 JSON: " + describe(t));
        }
        String prompt = Json.str(req, "prompt", "");
        if (prompt == null || prompt.trim().isEmpty()) throw new BadRequest("prompt 不能为空");

        String modelName = Json.str(req, "model", "");
        ModelConfig cfg = pickModel(modelName);
        if (cfg == null) throw new BadRequest("没有可用的模型配置");

        List<Message> msgs = new ArrayList<Message>();
        msgs.add(Message.user(prompt));
        GatewayPrompt.apply(msgs);

        ChatClient client = LlmFactory.create(cfg);
        if (client == null) throw new BadRequest("无法创建模型客户端");
        sActive.add(client);
        try {
            Result r = callModel(client, msgs, null);
            String text = r.message == null ? r.text : r.message.textOrEmpty();
            Map<String, Object> resp = new LinkedHashMap<String, Object>();
            resp.put("id", "cmpl-" + UUID.randomUUID().toString().substring(0, 20));
            resp.put("object", "text_completion");
            resp.put("created", Long.valueOf(System.currentTimeMillis() / 1000L));
            resp.put("model", modelName == null || modelName.isEmpty() ? cfg.model : modelName);
            Map<String, Object> choice = new LinkedHashMap<String, Object>();
            choice.put("index", Integer.valueOf(0));
            choice.put("text", text == null ? "" : text);
            choice.put("finish_reason", "stop");
            List<Object> choices = new ArrayList<Object>();
            choices.add(choice);
            resp.put("choices", choices);
            writeJson(out, 200, Json.write(resp), cors());
            return cfg.model;
        } finally {
            sActive.remove(client);
        }
    }

    // ------------------------------------------------------------------ 模型调用

    private static final class Result {
        String text = "";
        Message message;
    }

    /** 流式增量回调；返回 null 表示不推送。 */
    private interface DeltaSink {
        void onDelta(String text) throws IOException;
    }

    private static Result callModel(ChatClient client, List<Message> msgs, List<Tool> tools)
            throws Exception {
        return callModel(client, msgs, tools, null);
    }

    /**
     * 调模型并等待结束。
     *
     * @param sink 非 null 时，每个增量立刻回调（用于真正的流式转发）；
     *             回调内的 IO 异常会被记录并忽略，不打断上游读取。
     */
    private static Result callModel(final ChatClient client, List<Message> msgs, List<Tool> tools,
                                    final DeltaSink sink) throws Exception {
        final Object lock = new Object();
        final StringBuilder sb = new StringBuilder();
        final Throwable[] err = new Throwable[1];
        final boolean[] done = new boolean[1];

        client.chat(msgs, tools, new ChatClient.StreamCb() {
            public void onDelta(String text) {
                if (text == null || text.length() == 0) return;
                sb.append(text);
                if (sink != null) {
                    try {
                        sink.onDelta(text);
                    } catch (Throwable t) {
                        Log.d(TAG, "流式写入中断: " + describe(t));
                    }
                }
            }

            public void onReasoningDelta(String text) { }

            public void onDone(String full) {
                synchronized (lock) {
                    if (full != null && sb.length() == 0) sb.append(full);
                    done[0] = true;
                    lock.notifyAll();
                }
            }

            public void onError(Throwable t) {
                synchronized (lock) {
                    err[0] = t;
                    done[0] = true;
                    lock.notifyAll();
                }
            }
        });

        synchronized (lock) {
            long deadline = System.currentTimeMillis() + REQ_TIMEOUT_MS;
            while (!done[0]) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    try { client.cancel(); } catch (Throwable ignored) {}
                    throw new GatewayTimeout("上游模型响应超时（" + (REQ_TIMEOUT_MS / 1000) + "s）");
                }
                lock.wait(Math.min(left, 500));
            }
        }

        if (err[0] != null) {
            throw new UpstreamError(describe(err[0]));
        }

        Result r = new Result();
        r.text = sb.toString();
        Message last = lastMessageOf(client);
        if (last != null) {
            r.message = last;
            if ((last.text == null || last.text.isEmpty()) && r.text.length() > 0) {
                last.text = r.text;
            }
        }
        return r;
    }

    private static Message lastMessageOf(ChatClient c) {
        try {
            java.lang.reflect.Method m = c.getClass().getMethod("lastMessage");
            Object o = m.invoke(c);
            return (o instanceof Message) ? (Message) o : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 请求解析

    private static ModelConfig pickModel(String name) {
        List<ModelConfig> list = safeModels();
        if (name != null && !name.isEmpty() && !ALIAS.equals(name)) {
            for (int i = 0; i < list.size(); i++) {
                ModelConfig c = list.get(i);
                if (c == null) continue;
                if (name.equals(c.model) || name.equals(c.name) || name.equals(c.id)) return c;
            }
            if (sCfg != null && sCfg.defaultModelId != null && !sCfg.defaultModelId.isEmpty()) {
                for (int i = 0; i < list.size(); i++) {
                    ModelConfig c = list.get(i);
                    if (c != null && sCfg.defaultModelId.equals(c.id)) return c;
                }
            }
        }
        try {
            ModelConfig a = ModelStore.active();
            if (a != null) return a;
        } catch (Throwable ignored) {}
        return list.isEmpty() ? null : list.get(0);
    }

    @SuppressWarnings("unchecked")
    private static List<Message> parseMessages(Map<String, Object> req) {
        List<Message> outM = new ArrayList<Message>();
        Object raw = req.get("messages");
        if (!(raw instanceof List)) return outM;
        List<Object> arr = (List<Object>) raw;
        for (int i = 0; i < arr.size(); i++) {
            Object o = arr.get(i);
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) o;
            String role = Json.str(m, "role", "user");
            String text = extractContent(m.get("content"));

            Object tc = m.get("tool_calls");
            if ("assistant".equals(role) && tc instanceof List) {
                List<ToolCall> calls = new ArrayList<ToolCall>();
                List<Object> ca = (List<Object>) tc;
                for (int j = 0; j < ca.size(); j++) {
                    Object co = ca.get(j);
                    if (!(co instanceof Map)) continue;
                    Map<String, Object> cm = (Map<String, Object>) co;
                    Object fn = cm.get("function");
                    if (!(fn instanceof Map)) continue;
                    Map<String, Object> fm = (Map<String, Object>) fn;
                    ToolCall call = new ToolCall();
                    call.id = Json.str(cm, "id", "call_" + j);
                    call.name = Json.str(fm, "name", "tool");
                    Object argsObj = fm.get("arguments");
                    call.argumentsJson = (argsObj instanceof String) ? (String) argsObj : Json.write(argsObj);
                    calls.add(call);
                }
                outM.add(Message.assistantTools(text, calls));
                continue;
            }
            if ("tool".equals(role) || "function".equals(role)) {
                Message tm = Message.tool(Json.str(m, "tool_call_id", Json.str(m, "name", "tool")),
                        Json.str(m, "name", "tool"), text);
                outM.add(tm);
                continue;
            }
            if ("system".equals(role) || "developer".equals(role)) {
                outM.add(Message.sys(text));
                continue;
            }
            if ("assistant".equals(role)) {
                outM.add(Message.assistant(text));
                continue;
            }
            outM.add(Message.user(text));
        }
        return outM;
    }

    /** content 可能是字符串，也可能是 [{type:"text",text:"..."}] 数组。 */
    private static String extractContent(Object content) {
        if (content == null) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof List) {
            StringBuilder b = new StringBuilder();
            List<Object> arr = (List<Object>) content;
            for (int i = 0; i < arr.size(); i++) {
                Object o = arr.get(i);
                if (!(o instanceof Map)) continue;
                Map<String, Object> m = (Map<String, Object>) o;
                String type = Json.str(m, "type", "");
                if ("text".equals(type) || "input_text".equals(type) || "output_text".equals(type)) {
                    String t = Json.str(m, "text", "");
                    if (t.length() > 0) {
                        if (b.length() > 0) b.append('\n');
                        b.append(t);
                    }
                } else if (type.startsWith("image")) {
                    // 网关不做多模态转码，忽略图片但留痕
                    Log.d(TAG, "忽略图片输入");
                }
            }
            return b.toString();
        }
        return String.valueOf(content);
    }

    @SuppressWarnings("unchecked")
    private static List<Tool> parseTools(Map<String, Object> req) {
        Object raw = req.get("tools");
        if (!(raw instanceof List)) return null;
        List<Object> arr = (List<Object>) raw;
        List<Tool> tools = new ArrayList<Tool>();
        for (int i = 0; i < arr.size(); i++) {
            Object o = arr.get(i);
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) o;
            Object fn = m.get("function");
            Map<String, Object> fm = (fn instanceof Map) ? (Map<String, Object>) fn : m;
            String name = Json.str(fm, "name", "");
            if (name.isEmpty()) continue;
            String desc = Json.str(fm, "description", "");
            Object params = fm.get("parameters");
            Map<String, Object> schema;
            if (params instanceof Map) {
                schema = (Map<String, Object>) params;
            } else {
                schema = new LinkedHashMap<String, Object>();
                schema.put("type", "object");
                schema.put("properties", new LinkedHashMap<String, Object>());
            }
            tools.add(new Tool(name, desc, schema));
        }
        return tools.isEmpty() ? null : tools;
    }

    private static List<Object> toolCallsJson(List<ToolCall> calls) {
        List<Object> outL = new ArrayList<Object>();
        for (int i = 0; i < calls.size(); i++) {
            ToolCall c = calls.get(i);
            if (c == null) continue;
            Map<String, Object> fn = new LinkedHashMap<String, Object>();
            fn.put("name", c.name == null ? "tool" : c.name);
            fn.put("arguments", c.argumentsJson == null ? "{}" : c.argumentsJson);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", c.id == null ? "call_" + i : c.id);
            m.put("type", "function");
            m.put("function", fn);
            outL.add(m);
        }
        return outL;
    }

    private static double asDouble(Object o, double def) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        if (o instanceof String) {
            try { return Double.parseDouble((String) o); } catch (Throwable ignored) {}
        }
        return def;
    }

    private static List<ModelConfig> safeModels() {
        try {
            List<ModelConfig> l = ModelStore.list();
            return l == null ? Collections.<ModelConfig>emptyList() : l;
        } catch (Throwable t) {
            return Collections.<ModelConfig>emptyList();
        }
    }

    private static int safeModelCount() {
        return safeModels().size();
    }

    // ------------------------------------------------------------------ HTTP 底层

    private static Map<String, String> readHead(InputStream in, String[] firstLine) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0; // 0: 等 \r\n\r\n
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            if (buf.size() > MAX_HEAD) throw new IOException("请求头过大");
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
        }
        String head = buf.toString("UTF-8");
        String[] lines = head.split("\r\n");
        Map<String, String> headers = new LinkedHashMap<String, String>();
        if (lines.length > 0) firstLine[0] = lines[0].trim().isEmpty() ? null : lines[0].trim();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int c = line.indexOf(':');
            if (c <= 0) continue;
            String k = line.substring(0, c).trim().toLowerCase();
            String v = line.substring(c + 1).trim();
            headers.put(k, v);
        }
        return headers;
    }

    private static byte[] readBody(InputStream in, Map<String, String> headers) throws IOException {
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase().indexOf("chunked") >= 0) {
            return readChunked(in);
        }
        String cl = headers.get("content-length");
        int len = 0;
        if (cl != null) {
            try { len = Integer.parseInt(cl.trim()); } catch (Throwable ignored) {}
        }
        if (len <= 0) return new byte[0];
        if (len > MAX_BODY) throw new IOException("请求体过大");
        byte[] data = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(data, off, len - off);
            if (n < 0) break;
            off += n;
        }
        if (off < len) {
            byte[] cut = new byte[off];
            System.arraycopy(data, 0, cut, 0, off);
            return cut;
        }
        return data;
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            int size;
            try {
                size = Integer.parseInt(sizeLine.trim(), 16);
            } catch (Throwable t) {
                break;
            }
            if (size == 0) {
                // 读掉 trailer
                while (true) {
                    String l = readLine(in);
                    if (l == null || l.isEmpty()) break;
                }
                break;
            }
            if (out.size() + size > MAX_BODY) throw new IOException("请求体过大");
            byte[] chunk = new byte[size];
            int off = 0;
            while (off < size) {
                int n = in.read(chunk, off, size - off);
                if (n < 0) break;
                off += n;
            }
            out.write(chunk, 0, off);
            readLine(in); // 结尾 CRLF
        }
        return out.toByteArray();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) break;
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString("UTF-8");
    }

    private static Map<String, String> cors() {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("Access-Control-Allow-Origin", "*");
        h.put("Access-Control-Allow-Headers", "*");
        h.put("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
        return h;
    }

    private static void writeJson(OutputStream out, int code, String json) throws IOException {
        writeJson(out, code, json, null);
    }

    private static void writeJson(OutputStream out, int code, String json, Map<String, String> extra) throws IOException {
        writeSimple(out, code, "application/json; charset=utf-8",
                json.getBytes("UTF-8"), extra);
    }

    private static void writeSimple(OutputStream out, int code, String type, byte[] body,
                                    Map<String, String> extra) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        h.append("Content-Type: ").append(type).append("\r\n");
        h.append("Content-Length: ").append(body.length).append("\r\n");
        h.append("Connection: close\r\n");
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        h.append("\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }

    private static void writeStreamHead(OutputStream out) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: text/event-stream; charset=utf-8\r\n");
        h.append("Cache-Control: no-cache\r\n");
        h.append("Connection: close\r\n");
        h.append("X-Accel-Buffering: no\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n");
        h.append("Access-Control-Allow-Headers: *\r\n");
        h.append("\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        out.flush();
    }

    /** 纯文本增量块（流式主路径）。 */
    private static void writeDelta(OutputStream out, String id, long created, String model,
                                   String text, boolean first) throws IOException {
        Map<String, Object> delta = new LinkedHashMap<String, Object>();
        if (first) delta.put("role", "assistant");
        delta.put("content", text == null ? "" : text);

        Map<String, Object> choice = new LinkedHashMap<String, Object>();
        choice.put("index", Integer.valueOf(0));
        choice.put("delta", delta);
        choice.put("finish_reason", null);
        List<Object> choices = new ArrayList<Object>();
        choices.add(choice);

        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("id", id);
        root.put("object", "chat.completion.chunk");
        root.put("created", Long.valueOf(created));
        root.put("model", model);
        root.put("choices", choices);

        writeRaw(out, "data: " + Json.write(root) + "\n\n");
        out.flush();
    }

    private static void writeChunk(OutputStream out, String id, long created, String model,
                                   String text, List<ToolCall> calls, String finish,
                                   boolean first) throws IOException {
        Map<String, Object> delta = new LinkedHashMap<String, Object>();
        if (first) {
            delta.put("role", "assistant");
        }
        if (text != null && text.length() > 0) delta.put("content", text);
        if (calls != null && !calls.isEmpty()) delta.put("tool_calls", toolCallsJson(calls));

        Map<String, Object> choice = new LinkedHashMap<String, Object>();
        choice.put("index", Integer.valueOf(0));
        choice.put("delta", delta);
        choice.put("finish_reason", finish);
        List<Object> choices = new ArrayList<Object>();
        choices.add(choice);

        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("id", id);
        root.put("object", "chat.completion.chunk");
        root.put("created", Long.valueOf(created));
        root.put("model", model);
        root.put("choices", choices);

        writeRaw(out, "data: " + Json.write(root) + "\n\n");
        out.flush();
    }

    private static void writeStreamError(OutputStream out, String msg) throws IOException {
        writeRaw(out, "data: " + errorBody(msg, "server_error") + "\n\n");
        writeRaw(out, "data: [DONE]\n\n");
        out.flush();
    }

    private static void writeRaw(OutputStream out, String s) throws IOException {
        out.write(s.getBytes("UTF-8"));
    }

    private static String reason(int code) {
        if (code == 200) return "OK";
        if (code == 204) return "No Content";
        if (code == 400) return "Bad Request";
        if (code == 401) return "Unauthorized";
        if (code == 404) return "Not Found";
        if (code == 500) return "Internal Server Error";
        if (code == 504) return "Gateway Timeout";
        return "OK";
    }

    private static String errorBody(String msg, String type) {
        Map<String, Object> err = new LinkedHashMap<String, Object>();
        err.put("message", msg == null ? "error" : msg);
        err.put("type", type == null ? "server_error" : type);
        err.put("code", null);
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("error", err);
        return Json.write(root);
    }

    // ------------------------------------------------------------------ 鉴权与日志

    private static boolean authorized(Map<String, String> headers) {
        return authorized(headers, "");
    }

    private static boolean authorized(Map<String, String> headers, String query) {
        GatewayConfig c = sCfg;
        if (c == null || !c.requireKey) return true;
        String want = c.apiKey;
        if (want == null || want.isEmpty()) return true;
        String auth = headers.get("authorization");
        if (auth != null) {
            auth = auth.trim();
            if (auth.toLowerCase().startsWith("bearer ")) {
                return constantEquals(want, auth.substring(7).trim());
            }
            return constantEquals(want, auth);
        }
        String alt = headers.get("x-api-key");
        if (alt != null) return constantEquals(want, alt.trim());
        alt = headers.get("x-goog-api-key");
        if (alt != null) return constantEquals(want, alt.trim());
        String qk = queryParam(query, "key");
        return qk != null && constantEquals(want, qk.trim());
    }

    private static String queryParam(String query, String name) {
        if (query == null || query.length() == 0) return null;
        String[] parts = query.split("&");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            int eq = p.indexOf('=');
            String k = eq >= 0 ? p.substring(0, eq) : p;
            if (!name.equals(k)) continue;
            String v = eq >= 0 ? p.substring(eq + 1) : "";
            try {
                return java.net.URLDecoder.decode(v, "UTF-8");
            } catch (Throwable t) {
                return v;
            }
        }
        return null;
    }

    private static boolean constantEquals(String a, String b) {
        if (a == null || b == null) return false;
        if (a.length() != b.length()) return false;
        int d = 0;
        for (int i = 0; i < a.length(); i++) d |= a.charAt(i) ^ b.charAt(i);
        return d == 0;
    }

    private static void log(String line) {
        String entry = Util.humanTimeShort(System.currentTimeMillis()) + " " + line;
        sLogs.add(entry);
        while (sLogs.size() > LOG_MAX) {
            try { sLogs.remove(0); } catch (Throwable ignored) { break; }
        }
        Log.d(TAG, line);
    }

    private static void notifyState(final StateCb cb, final boolean running, final int port, final String err) {
        if (cb == null) return;
        Util.ui(new Runnable() {
            public void run() { cb.onState(running, port, err); }
        });
    }

    private static String describe(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m == null || m.isEmpty()) m = t.getClass().getSimpleName();
        if (t instanceof java.net.BindException) return "端口被占用或不可用：" + m;
        return m;
    }

    // ------------------------------------------------------------------ 异常类型

    private static final class BadRequest extends Exception {
        BadRequest(String m) { super(m); }
    }

    private static final class GatewayTimeout extends Exception {
        GatewayTimeout(String m) { super(m); }
    }

    private static final class UpstreamError extends Exception {
        UpstreamError(String m) { super(m); }
    }
}
