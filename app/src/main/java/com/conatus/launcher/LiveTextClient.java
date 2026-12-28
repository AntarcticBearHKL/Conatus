package com.conatus.launcher;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;

/**
 * Streaming text + tool calling client for Gemini generative models
 * (gemini-helium / gemini-3.5-flash-lite / ...).
 *
 * <p>Uses {@code :streamGenerateContent?alt=sse}. Unlike Gemini Live models,
 * these models return text and functionCall parts only — no audio output is
 * generated or billed. Raw model parts (including thoughtSignature) are
 * returned to the caller so multi-turn function-calling history stays valid.</p>
 */
final class LiveTextClient {
    private static final String TAG = "ConatusLiveText";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final int MAX_OUTPUT_TOKENS = 1536;

    interface Callback {
        void onTextDelta(String delta);

        void onThoughtDelta(String delta);

        void onComplete(JSONArray modelParts, String text, JSONArray functionCalls, JSONObject usage);

        void onError(String message);

        void onCanceled();
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final OkHttpClient httpClient;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "conatus-live-text");
        t.setDaemon(true);
        return t;
    });

    private long currentTurnId;
    private volatile Call activeCall;
    private volatile boolean closed;
    private boolean active;

    LiveTextClient() {
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(180, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();
    }

    static String thinkingLevel(String modelId, boolean thinkingEnabled) {
        if (thinkingEnabled) return "low";
        String model = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        if (model.contains("helium")
                || model.contains("3.5-flash-lite")
                || model.contains("3.1-flash-lite")) {
            return "minimal";
        }
        return "low";
    }

    void startTurn(LiveAgentConfig.Config cfg, String systemInstruction, JSONArray contents,
                   JSONArray tools, boolean thinkingEnabled, Callback callback) {
        runOnMain(() -> startTurnOnMain(cfg, systemInstruction, contents, tools, thinkingEnabled, callback));
    }

    private void startTurnOnMain(LiveAgentConfig.Config cfg, String systemInstruction, JSONArray contents,
                                 JSONArray tools, boolean thinkingEnabled, Callback callback) {
        if (closed) {
            callback.onError("实时模型客户端已关闭");
            return;
        }
        if (cfg == null || !cfg.hasKey() || !cfg.hasModel()) {
            callback.onError("Live Provider 未配置完整");
            return;
        }
        cancelInternal(true);
        final long turnId = ++currentTurnId;
        active = true;
        final JSONObject body;
        final Request request;
        try {
            body = buildBody(cfg, systemInstruction, contents, tools, thinkingEnabled);
            String base = cfg.baseURL == null ? "" : cfg.baseURL.trim().replaceAll("/+$", "");
            if (base.isEmpty()) base = LiveAgentConfig.GOOGLE_BASE_URL;
            String url = base + "/models/" + cfg.modelId + ":streamGenerateContent?alt=sse";
            request = new Request.Builder()
                    .url(url)
                    .header("x-goog-api-key", cfg.apiKey)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("User-Agent", "Conatus/2.1 (Android; Gemini Text)")
                    .post(RequestBody.create(body.toString(), JSON))
                    .build();
        } catch (Throwable error) {
            active = false;
            callback.onError("构建请求失败：" + shortMessage(error));
            return;
        }
        try {
            executor.execute(() -> runTurn(turnId, request, cfg, callback));
        } catch (Throwable error) {
            active = false;
            callback.onError("无法启动请求线程");
        }
    }

    private JSONObject buildBody(LiveAgentConfig.Config cfg, String systemInstruction, JSONArray contents,
                                 JSONArray tools, boolean thinkingEnabled) throws Exception {
        JSONObject body = new JSONObject();
        JSONObject system = new JSONObject();
        system.put("parts", new JSONArray().put(new JSONObject().put("text",
                systemInstruction == null ? "" : systemInstruction)));
        body.put("systemInstruction", system);
        body.put("contents", contents == null ? new JSONArray() : contents);
        if (tools != null && tools.length() > 0) body.put("tools", tools);
        JSONObject generation = new JSONObject();
        generation.put("maxOutputTokens", MAX_OUTPUT_TOKENS);
        JSONObject thinking = new JSONObject();
        thinking.put("thinkingLevel", thinkingLevel(cfg.modelId, thinkingEnabled));
        if (thinkingEnabled) thinking.put("includeThoughts", true);
        generation.put("thinkingConfig", thinking);
        body.put("generationConfig", generation);
        return body;
    }

    private void runTurn(long turnId, Request request, LiveAgentConfig.Config cfg, Callback callback) {
        Call call = httpClient.newCall(request);
        activeCall = call;
        if (closed || turnId != currentTurnId) {
            call.cancel();
            return;
        }
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) {
                String raw = "";
                ResponseBody errBody = response.body();
                if (errBody != null) raw = errBody.string();
                String message = parseErrorMessage(raw, response.code());
                String errorText;
                if (response.code() == 401 || response.code() == 403) {
                    errorText = "Gemini 鉴权失败（" + response.code() + "）：" + message;
                } else if (response.code() == 404) {
                    errorText = "模型不存在或不可用（404）：" + message;
                } else
                    errorText = "HTTP " + response.code() + " · " + message;
                deliverError(turnId, errorText, callback);
                return;
            }
            ResponseBody responseBody = response.body();
            if (responseBody == null) {
                deliverError(turnId, "Gemini API 无响应体", callback);
                return;
            }
            JSONArray modelParts = new JSONArray();
            JSONArray functionCalls = new JSONArray();
            StringBuilder fullText = new StringBuilder();
            JSONObject lastUsage = null;
            String streamError = null;
            String contentType = response.header("Content-Type", "");
            BufferedSource source = responseBody.source();
            if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/event-stream")) {
                String line;
                while ((line = source.readUtf8Line()) != null) {
                    if (closed || turnId != currentTurnId) return;
                    String trimmed = line.trim();
                    if (!trimmed.startsWith("data:")) continue;
                    String json = trimmed.substring(5).trim();
                    if (json.isEmpty() || "[DONE]".equals(json)) continue;
                    JSONObject ev;
                    try {
                        ev = new JSONObject(json);
                    } catch (Throwable ignored) {
                        continue;
                    }
                    String err = consumeEvent(ev, turnId, modelParts, functionCalls, fullText, callback);
                    if (err != null) {
                        streamError = err;
                        break;
                    }
                    JSONObject usage = ev.optJSONObject("usageMetadata");
                    if (usage != null) lastUsage = usage;
                }
            } else {
                String raw = responseBody.string();
                if (raw != null && !raw.trim().isEmpty()) {
                    try {
                        JSONObject ev = new JSONObject(raw.trim());
                        String err = consumeEvent(ev, turnId, modelParts, functionCalls, fullText, callback);
                        if (err != null) streamError = err;
                        JSONObject usage = ev.optJSONObject("usageMetadata");
                        if (usage != null) lastUsage = usage;
                    } catch (Throwable error) {
                        streamError = "无法解析响应：" + shortMessage(error);
                    }
                }
            }
            if (closed || turnId != currentTurnId) return;
            if (streamError != null) {
                deliverError(turnId, streamError, callback);
                return;
            }
            if (modelParts.length() == 0) {
                deliverError(turnId, "模型没有返回内容", callback);
                return;
            }
            final JSONArray finalParts = modelParts;
            final JSONArray finalCalls = functionCalls;
            final String finalText = fullText.toString().trim();
            final JSONObject finalUsage = lastUsage;
            active = false;
            main.post(() -> {
                if (closed || turnId != currentTurnId) return;
                callback.onComplete(finalParts, finalText, finalCalls, finalUsage);
            });
        } catch (IOException io) {
            if (call.isCanceled() || closed || turnId != currentTurnId) {
                deliverCanceled(turnId, callback);
                return;
            }
            deliverError(turnId, "网络连接中断：" + shortMessage(io), callback);
        } catch (Throwable error) {
            if (closed || turnId != currentTurnId) {
                deliverCanceled(turnId, callback);
                return;
            }
            deliverError(turnId, "请求失败：" + shortMessage(error), callback);
        } finally {
            if (activeCall == call) activeCall = null;
        }
    }

    /** Consumes one streamGenerateContent event; returns an error message when the event is fatal. */
    private String consumeEvent(JSONObject ev, long turnId, JSONArray modelParts, JSONArray functionCalls,
                                StringBuilder fullText, Callback callback) {
        if (ev.has("error") && !ev.isNull("error")) {
            JSONObject err = ev.optJSONObject("error");
            return err == null ? ev.optString("message", "Gemini 返回错误")
                    : err.optString("message", err.optString("code", "Gemini 返回错误"));
        }
        JSONArray candidates = ev.optJSONArray("candidates");
        if (candidates == null || candidates.length() == 0) return null;
        JSONObject candidate = candidates.optJSONObject(0);
        if (candidate == null) return null;
        JSONObject content = candidate.optJSONObject("content");
        JSONArray parts = content == null ? null : content.optJSONArray("parts");
        if (parts != null) {
            for (int i = 0; i < parts.length(); i += 1) {
                JSONObject part = parts.optJSONObject(i);
                if (part == null) continue;
                JSONObject functionCall = part.optJSONObject("functionCall");
                String text = part.optString("text", "");
                boolean thought = part.optBoolean("thought", false);
                boolean hasSignature = part.has("thoughtSignature");
                if (functionCall != null) {
                    functionCalls.put(functionCall);
                }
                if (!text.isEmpty() && thought) {
                    final String thoughtDelta = text;
                    main.post(() -> {
                        if (closed || turnId != currentTurnId) return;
                        callback.onThoughtDelta(thoughtDelta);
                    });
                } else if (!text.isEmpty() && !thought) {
                    fullText.append(text);
                    final String delta = text;
                    main.post(() -> {
                        if (closed || turnId != currentTurnId) return;
                        callback.onTextDelta(delta);
                    });
                }
                if (functionCall != null || !text.isEmpty() || hasSignature || thought) {
                    modelParts.put(part);
                }
            }
        }
        return null;
    }

    private void deliverError(long turnId, String message, Callback callback) {
        active = false;
        main.post(() -> {
            if (closed || turnId != currentTurnId) return;
            callback.onError(message);
        });
    }

    private void deliverCanceled(long turnId, Callback callback) {
        main.post(() -> {
            if (closed || turnId != currentTurnId) return;
            callback.onCanceled();
        });
    }

    boolean isActive() {
        return active;
    }

    /** Cancels the in-flight request; partial output is not committed to history. */
    void cancel() {
        runOnMain(() -> cancelInternal(false));
    }

    private void cancelInternal(boolean silent) {
        long old = currentTurnId;
        currentTurnId++;
        boolean wasActive = active;
        active = false;
        Call call = activeCall;
        activeCall = null;
        if (call != null) {
            try {
                call.cancel();
            } catch (Throwable ignored) {
            }
        }
        if (!silent && wasActive && old != 0L) {
            // Session initiated the cancel and updates its own state; no callback needed.
        }
    }

    void close() {
        runOnMain(() -> {
            if (closed) return;
            closed = true;
            cancelInternal(true);
            try {
                executor.shutdownNow();
            } catch (Throwable ignored) {
            }
            try {
                httpClient.dispatcher().executorService().shutdown();
                httpClient.connectionPool().evictAll();
            } catch (Throwable ignored) {
            }
        });
    }

    private static String parseErrorMessage(String raw, int status) {
        String message = "";
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                JSONObject json = new JSONObject(raw);
                Object err = json.opt("error");
                if (err instanceof JSONObject) {
                    JSONObject obj = (JSONObject) err;
                    message = obj.optString("message", obj.optString("msg", obj.optString("code", "")));
                } else if (err instanceof String) {
                    message = (String) err;
                } else {
                    message = json.optString("message", "");
                }
            } catch (Throwable ignored) {
                message = raw.trim();
            }
        }
        if (message.isEmpty()) message = "HTTP " + status;
        if (message.length() > 260) message = message.substring(0, 260) + "…";
        return message;
    }

    private void runOnMain(Runnable runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) runnable.run();
        else main.post(runnable);
    }

    private static String shortMessage(Throwable error) {
        if (error == null) return "unknown";
        String message = error.getMessage();
        if (message == null || message.trim().isEmpty()) message = error.getClass().getSimpleName();
        return message.length() > 140 ? message.substring(0, 140) : message;
    }
}
