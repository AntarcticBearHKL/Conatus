package com.conatus.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import java.util.Locale;

/**
 * Resolves the Gemini text/vision model runtime for Conatus Live.
 *
 * <p>Live reads only the dedicated Live Provider slot
 * ({@link ProviderStore#MODE_LIVE}), independent from the normal LLM Provider
 * and AR Provider. The floating live agent uses local VAD audio capture plus
 * on-demand screen frames and calls a Gemini text-output model (default
 * {@code gemini-helium}); Gemini Live speech-output models are not used.</p>
 */
final class LiveAgentConfig {
    static final String PREFS = "conatus_live_agent";
    static final String PREF_MODEL = "model";
    static final String PREF_LAST_MODE = "mode";
    static final String PREF_ANNOTATIONS = "annotations";
    static final String PREF_PROACTIVE = "proactive";
    static final String PREF_THINKING = "thinking";

    static final int MODE_DRIVE = 0;
    static final int MODE_GUIDE = 1;

    static final String PROVIDER_LABEL = "Live Provider";
    static final String PROTOCOL_GOOGLE = "google-generative";
    static final String GOOGLE_BASE_URL = "https://generativelanguage.googleapis.com/v1beta";

    static final String MODEL_HELIUM = "gemini-helium";
    static final String MODEL_FLASH_LITE = "gemini-3.5-flash-lite";

    /** Presets shown in the HUD picker; any compatible Gemini text model id can also be entered. */
    static final String[] GOOGLE_PRESET_MODEL_IDS = {
            MODEL_HELIUM, MODEL_FLASH_LITE
    };

    static final class Config {
        String apiKey = "";
        String keySource = "";
        String modelId = "";
        String modelLabel = "";
        String providerLabel = PROVIDER_LABEL;
        String protocol = PROTOCOL_GOOGLE;
        String baseURL = GOOGLE_BASE_URL;

        boolean hasKey() {
            return !TextUtils.isEmpty(apiKey);
        }

        boolean hasModel() {
            return !TextUtils.isEmpty(modelId);
        }

        boolean available() {
            return hasKey() && hasModel();
        }

        boolean isGoogle() {
            return PROTOCOL_GOOGLE.equalsIgnoreCase(protocol);
        }

        String displayName() {
            if (!hasModel()) return "未选择模型 · " + providerLabel;
            return modelLabel + " · " + providerLabel;
        }
    }

    private LiveAgentConfig() {
    }

    static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, 0);
    }

    static Config resolve(Context context) {
        Config config = new Config();
        if (context == null) return config;
        Context app = context.getApplicationContext();
        ProviderStore.init(app);
        SharedPreferences prefs = prefs(app);
        ProviderStore.Config live = ProviderStore.active(app, ProviderStore.MODE_LIVE);
        if (live != null) {
            applyLiveProvider(config, live, prefs);
            return config;
        }
        String prefModel = normalizeModel(prefs.getString(PREF_MODEL, ""));
        config.modelId = prefModel;
        config.modelLabel = modelLabel(prefModel);
        config.protocol = PROTOCOL_GOOGLE;
        config.baseURL = GOOGLE_BASE_URL;
        return config;
    }

    private static void applyLiveProvider(Config config, ProviderStore.Config live,
                                          SharedPreferences prefs) {
        String providerName = clean(live.providerName);
        config.providerLabel = providerName.isEmpty() ? PROVIDER_LABEL : providerName;
        String protocol = clean(live.protocol);
        config.protocol = protocol.isEmpty() ? PROTOCOL_GOOGLE : protocol;
        String base = clean(live.baseURL);
        if (base.isEmpty() && PROTOCOL_GOOGLE.equalsIgnoreCase(config.protocol)) {
            base = GOOGLE_BASE_URL;
        }
        config.baseURL = base;
        config.apiKey = clean(live.apiKey);
        config.keySource = config.hasKey() ? "live-provider" : "";

        String providerModel = normalizeModel(live.modelId);
        String prefModel = normalizeModel(prefs.getString(PREF_MODEL, ""));
        String model = providerModel;
        if (!prefModel.isEmpty() && modelCompatible(config.protocol, prefModel)) {
            model = prefModel;
        }
        config.modelId = model;
        String label = modelLabel(model);
        if (label.equals(model) && model.equals(providerModel)) {
            String providerModelName = clean(live.modelName);
            if (!providerModelName.isEmpty()) label = providerModelName;
        }
        config.modelLabel = model.isEmpty() ? "" : label;
    }

    private static boolean modelCompatible(String protocol, String model) {
        if (model == null || model.isEmpty()) return false;
        if (PROTOCOL_GOOGLE.equalsIgnoreCase(protocol)) {
            String id = model.toLowerCase(Locale.ROOT);
            // Only Gemini text-output models are valid for the local-VAD Live pipeline;
            // ignore stale Live API / media-generation overrides from older versions.
            return !(id.contains("live") || id.contains("robotics") || id.contains("transcribe")
                    || id.contains("tts") || id.contains("image") || id.contains("embedding")
                    || id.contains("decision") || id.contains("lyria") || id.contains("omni"));
        }
        return true;
    }

    /** Writes the key into the Live Provider slot (creating the default Google state if needed). */
    static void saveKey(Context context, String key) {
        if (context == null) return;
        ProviderStore.ensureDefaultLiveState(context, clean(key));
    }

    static void setModel(Context context, String modelId) {
        if (context == null) return;
        String value = normalizeModel(modelId);
        SharedPreferences.Editor editor = prefs(context).edit();
        if (value.isEmpty()) editor.remove(PREF_MODEL);
        else editor.putString(PREF_MODEL, value);
        editor.apply();
    }

    static boolean hasKey(Context context) {
        return resolve(context).hasKey();
    }

    static boolean hasModel(Context context) {
        return resolve(context).hasModel();
    }

    static String[] presetModelIds(Context context) {
        return GOOGLE_PRESET_MODEL_IDS;
    }

    static String modelLabel(String modelId) {
        String id = normalizeModel(modelId);
        if (id.isEmpty()) return "";
        switch (id.toLowerCase(Locale.ROOT)) {
            case MODEL_HELIUM:
            case "gemini-4-helium":
                return "Gemini Helium";
            case MODEL_FLASH_LITE:
                return "Gemini 3.5 Flash-Lite";
            case "gemini-3.8-flash":
                return "Gemini 3.8 Flash";
            case "gemini-3.1-flash-lite":
                return "Gemini 3.1 Flash-Lite";
            case "gemini-4-hydrogen":
                return "Gemini 4 Hydrogen";
            case "gemini-4-neon":
                return "Gemini 4 Neon";
            case "gemini-4-carbon":
                return "Gemini 4 Carbon";
            default:
                return id;
        }
    }

    static String masking(String key) {
        String value = clean(key);
        if (value.length() <= 8) return value.isEmpty() ? "" : "••••";
        return value.substring(0, 4) + "…" + value.substring(value.length() - 4);
    }

    static String normalizeModel(String value) {
        String model = clean(value);
        if (model.isEmpty() || !model.matches("[A-Za-z0-9._\\-/:]+")) return "";
        return model;
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }
}
