package com.dsh.agent.llm.gemini;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Json;
import com.dsh.agent.core.Log;
import com.dsh.agent.llm.ChatClient;
import com.dsh.agent.llm.Message;
import com.dsh.agent.llm.ModelConfig;
import com.dsh.agent.llm.Tool;
import com.dsh.agent.llm.ToolCall;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Google Gemini generateContent 客户端（streamGenerateContent + alt=sse）。
 *
 * <p>POST {base}/v1beta/models/{model}:streamGenerateContent?alt=sse&key=xxx。
 * 每个 SSE data 行是一个完整 JSON 对象，取 candidates[0].content.parts[]：
 * text 分片回调 onDelta，functionCall 组装成 ToolCall。最后一条 assistant 消息
 * 放在 {@link #lastMessage()}。</p>
 */
public class GeminiClient implements ChatClient {

    private static final String TAG = "Gemini";
    private static final String DEFAULT_BASE = "https://generativelanguage.googleapis.com";
    private static final int ERR_LIMIT = 4000;

    private static final ChatClient.StreamCb NOOP = new ChatClient.StreamCb() {
        @Override public void onDelta(String text) {}
        @Override public void onReasoningDelta(String text) {}
        @Override public void onDone(String fullText) {}
        @Override public void onError(Throwable t) {}
    };

    private final ModelConfig cfg;

    private volatile Message lastAssistantMessage;
    private volatile HttpURLConnection conn;
    private volatile Thread worker;
    private volatile InputStream stream;
    private volatile boolean cancelled;
    private volatile boolean busy;

    public GeminiClient(ModelConfig cfg) {
        this.cfg = cfg == null ? new ModelConfig() : cfg;
    }

    /** 最近一次成功收完的 assistant 消息（可能是 functionCall）。 */
    public Message lastMessage() {
        return lastAssistantMessage;
    }

    @Override
    public boolean isBusy() {
        return busy;
    }

    @Override
    public void chat(final List<Message> msgs, final List<Tool> tools, final ChatClient.StreamCb cb) {
        final ChatClient.StreamCb call = cb == null ? NOOP : cb;
        if (busy) {
            call.onError(new IllegalStateException("GeminiClient 正在处理上一个请求"));
            return;
        }
        cancelled = false;
        busy = true;
        try {
            App.io().execute(new Runnable() {
                @Override
                public void run() {
                    worker = Thread.currentThread();
                    try {
                        doChat(msgs, tools, call);
                    } catch (Throwable t) {
                        if (cancelled) {
                            Log.d(TAG, "请求已取消");
                        } else {
                            Log.e(TAG, "chat 失败: " + describe(t), t);
                            busy = false;   // 回调里就能直接发下一个请求
                            call.onError(t);
                        }
                    } finally {
                        busy = false;
                        worker = null;
                        closeQuietly();
                    }
                }
            });
        } catch (Throwable t) {
            busy = false;
            call.onError(t);
        }
    }

    @Override
    public void cancel() {
        cancelled = true;
        Thread w = worker;
        if (w != null) {
            try {
                w.interrupt();
            } catch (Throwable ignored) {}
        }
        abortIo();
    }

    // ------------------------------------------------------------------ HTTP

    private void doChat(List<Message> msgs, List<Tool> tools, ChatClient.StreamCb cb) throws IOException {
        if (cancelled) throw new IOException("cancelled by client");
        String url = endpoint();
        String payload = buildBody(msgs, tools);
        byte[] bytes = payload.getBytes("UTF-8");
        Log.d(TAG, "POST " + maskKey(url) + " model=" + cfg.model + " bytes=" + bytes.length);

        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        conn = c;
        int timeoutMs = Math.max(5, cfg.timeoutSec <= 0 ? 120 : cfg.timeoutSec) * 1000;
        try {
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setUseCaches(false);
            c.setRequestProperty("content-type", "application/json");
            c.setRequestProperty("accept", "text/event-stream");
            if (cfg.extraHeaders != null) {
                for (Map.Entry<String, String> e : cfg.extraHeaders.entrySet()) {
                    if (e.getKey() == null || e.getKey().trim().isEmpty()) continue;
                    c.setRequestProperty(e.getKey().trim(), e.getValue() == null ? "" : e.getValue());
                }
            }
            OutputStream os = c.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();

            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                String err = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream(), ERR_LIMIT);
                throw new IOException("HTTP " + code + " " + safe(c.getResponseMessage()) + " " + brief(err, 800));
            }
            Log.d(TAG, "HTTP " + code + " content-type=" + safe(c.getContentType()));

            InputStream in = c.getInputStream();
            stream = in;
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"), 8192);
            readSse(br, cb);
        } finally {
            try {
                c.disconnect();
            } catch (Throwable ignored) {}
        }
    }

    private void readSse(BufferedReader br, ChatClient.StreamCb cb) throws IOException {
        GeminiStream st = new GeminiStream(cb);
        StringBuilder whole = new StringBuilder();
        boolean jsonMode = false;
        int frames = 0;

        String line;
        while ((line = br.readLine()) != null) {
            if (cancelled) throw new IOException("cancelled by client");
            String t = line.trim();
            if (!jsonMode) {
                if (t.isEmpty() || t.startsWith(":")) continue;
                if (t.charAt(0) == '{' || t.charAt(0) == '[') {   // 非 SSE 兜底
                    jsonMode = true;
                    whole.append(line).append('\n');
                    continue;
                }
                if (!t.startsWith("data:")) continue;
                String data = t.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                frames++;
                st.onFrame(data);
            } else {
                whole.append(line).append('\n');
            }
        }

        if (jsonMode) {
            Log.d(TAG, "非 SSE 响应，按整段 JSON 解析");
            handleWholeBody(whole.toString(), cb);
            return;
        }
        if (frames == 0) throw new IOException("响应里没有任何 SSE data 行");
        st.finish();
    }

    /** 兜底：整段 JSON（单个 response 或 response 数组）。 */
    private void handleWholeBody(String body, ChatClient.StreamCb cb) throws IOException {
        Object root;
        try {
            root = Json.parse(body);
        } catch (RuntimeException e) {
            throw new IOException("响应不是合法 JSON: " + brief(body, 400));
        }
        List<Object> chunks = new ArrayList<Object>();
        if (root instanceof List) {
            chunks = asList(root);
        } else if (asObj(root) != null) {
            chunks.add(root);
        } else {
            throw new IOException("响应不是 JSON 对象: " + brief(body, 400));
        }
        GeminiStream st = new GeminiStream(cb);
        for (Object o : chunks) {
            Map<String, Object> m = asObj(o);
            if (m != null) st.consume(m);
        }
        st.finish();
    }

    // ------------------------------------------------------------- SSE state

    /** 一次流的累积状态：文本、functionCall、结束原因。 */
    private final class GeminiStream {
        private final ChatClient.StreamCb cb;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        private final List<ToolCall> calls = new ArrayList<ToolCall>();
        private String finishReason;

        GeminiStream(ChatClient.StreamCb cb) {
            this.cb = cb;
        }

        void onFrame(String data) throws IOException {
            Map<String, Object> ev;
            try {
                ev = asObj(Json.parse(data));
            } catch (RuntimeException e) {
                Log.d(TAG, "跳过坏的 data 行: " + brief(data, 200));
                return;
            }
            if (ev == null) return;
            consume(ev);
        }

        void consume(Map<String, Object> ev) throws IOException {
            Map<String, Object> err = asObj(ev.get("error"));
            if (err != null) {
                throw new IOException("Gemini 错误 " + asStr(err.get("code"))
                        + " " + safe(asStr(err.get("status"))) + ": " + safe(asStr(err.get("message"))));
            }
            List<Object> cands = asList(ev.get("candidates"));
            if (cands == null || cands.isEmpty()) {
                if (ev.get("promptFeedback") != null) {
                    Log.d(TAG, "promptFeedback=" + brief(Json.write(ev.get("promptFeedback")), 300));
                }
                return;
            }
            Map<String, Object> cand = asObj(cands.get(0));
            if (cand == null) return;
            String fr = asStr(cand.get("finishReason"));
            if (!isEmpty(fr)) finishReason = fr;

            Map<String, Object> content = asObj(cand.get("content"));
            if (content == null) return;
            List<Object> parts = asList(content.get("parts"));
            if (parts == null) return;
            for (Object po : parts) {
                Map<String, Object> p = asObj(po);
                if (p == null) continue;
                Map<String, Object> fc = asObj(p.get("functionCall"));
                if (fc != null) {
                    addCall(fc);
                    continue;
                }
                String tx = asStr(p.get("text"));
                if (tx == null || tx.isEmpty()) continue;
                if (Json.b(p, "thought", false)) {
                    reasoning.append(tx);
                    cb.onReasoningDelta(tx);
                } else {
                    text.append(tx);
                    cb.onDelta(tx);
                }
            }
        }

        private void addCall(Map<String, Object> fc) {
            String name = asStr(fc.get("name"));
            if (isEmpty(name)) {
                Log.d(TAG, "functionCall 缺少 name，忽略");
                return;
            }
            // 同名连续调用是不同工具调用，按 name+参数判断是否同一个分片
            String args = "{}";
            Object a = fc.get("args");
            if (a != null) {
                try {
                    args = Json.write(a);
                } catch (RuntimeException ignored) {}
            }
            ToolCall tc = new ToolCall();
            tc.id = "call_" + java.util.UUID.randomUUID().toString();
            tc.name = name;
            tc.argumentsJson = args;
            calls.add(tc);
            Log.d(TAG, "functionCall name=" + name + " argsLen=" + args.length());
        }

        void finish() throws IOException {
            if ("SAFETY".equals(finishReason) || "RECITATION".equals(finishReason)
                    || "PROHIBITED_CONTENT".equals(finishReason)) {
                Log.d(TAG, "内容被安全策略拦截 finishReason=" + finishReason);
            }
            Log.d(TAG, "流结束 finishReason=" + safe(finishReason)
                    + " textLen=" + text.length() + " toolCalls=" + calls.size());
            publish(text.toString(),
                    reasoning.length() == 0 ? null : reasoning.toString(), calls, cb);
        }
    }

    private void publish(String text, String reasoning, List<ToolCall> calls, ChatClient.StreamCb cb) {
        Message m = new Message();
        m.role = Message.Role.ASSISTANT;
        m.text = text == null ? "" : text;
        if (reasoning != null && !reasoning.isEmpty()) m.reasoning = reasoning;
        if (calls != null && !calls.isEmpty()) m.toolCalls = calls;
        lastAssistantMessage = m;
        busy = false;   // 回调里就能直接发下一个请求
        cb.onDone(m.text);
    }

    // ------------------------------------------------------------ body build

    private String buildBody(List<Message> msgs, List<Tool> tools) {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("contents", wireContents(msgs));
        String system = systemText(msgs);
        if (!system.isEmpty()) {
            Map<String, Object> si = new LinkedHashMap<String, Object>();
            List<Object> parts = new ArrayList<Object>();
            parts.add(textPart(system));
            si.put("parts", parts);
            body.put("systemInstruction", si);
        }
        Map<String, Object> gen = new LinkedHashMap<String, Object>();
        gen.put("temperature", cfg.temperature);
        if (cfg.maxTokens > 0) gen.put("maxOutputTokens", cfg.maxTokens);
        body.put("generationConfig", gen);
        if (tools != null && !tools.isEmpty()) {
            List<Object> decls = new ArrayList<Object>();
            for (Tool t : tools) {
                if (t == null || isEmpty(t.name)) continue;
                Map<String, Object> d = new LinkedHashMap<String, Object>();
                d.put("name", t.name);
                d.put("description", t.description == null ? "" : t.description);
                Map<String, Object> params = t.parameters;
                if (params == null || params.isEmpty()) {
                    params = new LinkedHashMap<String, Object>();
                    params.put("type", "object");
                    params.put("properties", new LinkedHashMap<String, Object>());
                }
                d.put("parameters", params);
                decls.add(d);
            }
            if (!decls.isEmpty()) {
                List<Object> toolList = new ArrayList<Object>();
                Map<String, Object> one = new LinkedHashMap<String, Object>();
                one.put("functionDeclarations", decls);
                toolList.add(one);
                body.put("tools", toolList);
            }
        }
        if (cfg.extraBody != null) {
            for (Map.Entry<String, String> e : cfg.extraBody.entrySet()) {
                if (e.getKey() == null || e.getKey().trim().isEmpty()) continue;
                body.put(e.getKey().trim(), coerce(e.getValue()));
            }
        }
        return Json.write(body);
    }

    private String systemText(List<Message> msgs) {
        StringBuilder sb = new StringBuilder();
        String pre = cfg.systemPrompt == null ? "" : cfg.systemPrompt.trim();
        if (!pre.isEmpty()) sb.append(pre);
        if (msgs != null) {
            for (Message m : msgs) {
                if (m == null || m.role != Message.Role.SYSTEM) continue;
                String t = m.text == null ? "" : m.text.trim();
                if (t.isEmpty() || t.equals(pre) || sb.indexOf(t) >= 0) continue;
                if (sb.length() > 0) sb.append("\n\n");
                sb.append(t);
            }
        }
        return sb.toString();
    }

    private List<Object> wireContents(List<Message> msgs) {
        List<Object> out = new ArrayList<Object>();
        if (msgs == null) return out;
        // toolCallId -> 工具名，functionResponse 需要 name 而非 id
        Map<String, String> callNames = new LinkedHashMap<String, String>();

        for (Message m : msgs) {
            if (m == null || m.role == Message.Role.SYSTEM) continue;
            List<Object> parts = new ArrayList<Object>();
            String role;
            if (m.role == Message.Role.ASSISTANT) {
                role = "model";
                if (m.text != null && !m.text.isEmpty()) parts.add(textPart(m.text));
                if (m.toolCalls != null) {
                    for (ToolCall tc : m.toolCalls) {
                        if (tc == null || isEmpty(tc.name)) continue;
                        if (!isEmpty(tc.id)) callNames.put(tc.id, tc.name);
                        Map<String, Object> fc = new LinkedHashMap<String, Object>();
                        fc.put("name", tc.name);
                        fc.put("args", parseObj(tc.argumentsJson));
                        Map<String, Object> p = new LinkedHashMap<String, Object>();
                        p.put("functionCall", fc);
                        parts.add(p);
                    }
                }
            } else if (m.role == Message.Role.TOOL) {
                role = "user";
                String name = !isEmpty(m.toolName) ? m.toolName : callNames.get(m.toolCallId);
                if (isEmpty(name)) name = "tool";
                Map<String, Object> resp = new LinkedHashMap<String, Object>();
                resp.put("content", (m.text == null || m.text.isEmpty()) ? "(no output)" : m.text);
                Map<String, Object> fr = new LinkedHashMap<String, Object>();
                fr.put("name", name);
                fr.put("response", resp);
                Map<String, Object> p = new LinkedHashMap<String, Object>();
                p.put("functionResponse", fr);
                parts.add(p);
            } else {
                role = "user";
                String b64 = stripDataUrl(m.imageBase64);
                if (!isEmpty(b64)) {
                    Map<String, Object> inline = new LinkedHashMap<String, Object>();
                    inline.put("mimeType", sniffMediaType(b64));
                    inline.put("data", b64);
                    Map<String, Object> p = new LinkedHashMap<String, Object>();
                    p.put("inlineData", inline);
                    parts.add(p);
                }
                if (m.text != null && !m.text.isEmpty()) parts.add(textPart(m.text));
            }
            appendParts(out, role, parts);
        }
        return out;
    }

    /** Gemini 要求 user / model 交替，连续同角色必须合并。 */
    private static void appendParts(List<Object> out, String role, List<Object> parts) {
        if (parts.isEmpty()) return;
        if (!out.isEmpty()) {
            Map<String, Object> last = asObj(out.get(out.size() - 1));
            if (last != null && role.equals(asStr(last.get("role")))) {
                List<Object> exist = asList(last.get("parts"));
                if (exist != null) {
                    exist.addAll(parts);
                    return;
                }
            }
        }
        Map<String, Object> c = new LinkedHashMap<String, Object>();
        c.put("role", role);
        c.put("parts", parts);
        out.add(c);
    }

    private static Map<String, Object> textPart(String text) {
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("text", text);
        return p;
    }

    // ------------------------------------------------------------------ 工具

    private String endpoint() throws IOException {
        String base = cfg.baseUrl == null ? "" : cfg.baseUrl.trim();
        if (base.isEmpty()) base = DEFAULT_BASE;
        String model = cfg.model == null ? "" : cfg.model.trim();
        if (model.isEmpty()) throw new IOException("Gemini 模型名（model）为空");
        if (model.startsWith("models/")) model = model.substring(7);
        StringBuilder sb = new StringBuilder();
        sb.append(joinUrl(base, "/v1beta/models/"));
        sb.append(model).append(":streamGenerateContent");
        sb.append("?alt=sse");
        String key = cfg.apiKey == null ? "" : cfg.apiKey.trim();
        if (!key.isEmpty()) sb.append("&key=").append(enc(key));
        return sb.toString();
    }

    /** query 值编码（空格编成 %20 而不是 +，避免个别网关把 + 当字面量）。 */
    private static String enc(String v) throws IOException {
        return URLEncoder.encode(v == null ? "" : v, "UTF-8").replace("+", "%20");
    }

    /** baseUrl + 路径拼接；base 已带 /v1beta（或 /v1beta/models）时不重复。 */
    static String joinUrl(String baseIn, String path) {
        String base = baseIn == null ? "" : baseIn.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String p = path == null ? "" : path.trim();
        if (p.isEmpty()) return base;
        if (!p.startsWith("/")) p = "/" + p;
        if (base.endsWith("/v1beta/models")) {
            if (p.startsWith("/v1beta/models/")) return base + p.substring("/v1beta/models".length());
            return base + p;
        }
        if (base.endsWith("/v1beta") && p.startsWith("/v1beta/")) p = p.substring("/v1beta".length());
        if (base.indexOf(":streamGenerateContent") >= 0) return base;
        return base + p;
    }

    private static Map<String, Object> parseObj(String json) {
        if (isEmpty(json)) return new LinkedHashMap<String, Object>();
        try {
            Map<String, Object> m = asObj(Json.parse(json.trim()));
            return m == null ? new LinkedHashMap<String, Object>() : m;
        } catch (RuntimeException e) {
            Log.d(TAG, "tool 参数不是 JSON 对象，按空对象发送");
            return new LinkedHashMap<String, Object>();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObj(Object o) {
        return (o instanceof Map) ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        return (o instanceof List) ? (List<Object>) o : null;
    }

    private static String asStr(Object o) {
        if (o == null) return null;
        if (o instanceof String) return (String) o;
        if (o instanceof Number || o instanceof Boolean) return String.valueOf(o);
        return null;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    /** 日志遮 key。 */
    private String maskKey(String url) {
        String s = url == null ? "" : url;
        int i = s.indexOf("key=");
        if (i >= 0) {
            int end = s.indexOf('&', i);
            s = s.substring(0, i + 4) + "***" + (end >= 0 ? s.substring(end) : "");
        }
        String k = cfg.apiKey;
        if (k != null && k.length() >= 6) s = s.replace(k, "***");
        return s;
    }

    private static String describe(Throwable t) {
        if (t == null) return "unknown";
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null || m.isEmpty() ? "" : (": " + brief(m, 300)));
    }

    private static String brief(String s, int max) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ');
        return t.length() <= max ? t : (t.substring(0, max) + "…");
    }

    private static String readAll(InputStream in, int max) {
        if (in == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() >= max) break;
            }
        } catch (IOException ignored) {
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {}
        }
        try {
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 取消时的断流。故意放到别的线程：部分实现上 close()/disconnect() 会一直等到
     * 挂起的 read 返回，放在调用线程里会把 cancel() 变成阻塞调用（UI 线程会卡住）。
     * 先关流再断连接，两者都要做，任一能生效就能把读线程踢出来。
     */
    private void abortIo() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                closeQuietly();
            }
        }, "llm-abort");
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable ignored) {
            closeQuietly();
        }
    }

    /**
     * 关流 + 断连接，让阻塞在 readLine 的线程抛异常退出。
     */
    private void closeQuietly() {
        InputStream in = stream;
        stream = null;
        if (in != null) {
            try {
                in.close();
            } catch (Throwable ignored) {}
        }
        HttpURLConnection c = conn;
        conn = null;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Throwable ignored) {}
        }
    }

    private static Object coerce(String v) {
        if (v == null) return null;
        String t = v.trim();
        if (t.isEmpty()) return "";
        char c = t.charAt(0);
        boolean maybeJson = c == '{' || c == '[' || c == '-' || (c >= '0' && c <= '9')
                || "true".equals(t) || "false".equals(t) || "null".equals(t);
        if (maybeJson) {
            try {
                return Json.parse(t);
            } catch (RuntimeException ignored) {}
        }
        return v;
    }

    private static String stripDataUrl(String b64) {
        if (b64 == null) return null;
        String s = b64.trim();
        if (s.startsWith("data:")) {
            int i = s.indexOf("base64,");
            if (i > 0) return s.substring(i + 7);
        }
        return s;
    }

    private static String sniffMediaType(String b64) {
        if (b64 == null) return "image/jpeg";
        if (b64.startsWith("/9j/")) return "image/jpeg";
        if (b64.startsWith("iVBOR")) return "image/png";
        if (b64.startsWith("R0lGOD")) return "image/gif";
        if (b64.startsWith("UklGR")) return "image/webp";
        return "image/jpeg";
    }
}
