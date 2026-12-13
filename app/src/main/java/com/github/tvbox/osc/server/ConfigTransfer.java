package com.github.tvbox.osc.server;

import com.github.tvbox.osc.util.HawkConfig;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.orhanobut.hawk.Hawk;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Whitelisted JSON export/import with strict validation for web config backup & restore.
 * Validation logic is pure Java (Gson only) so it runs in plain JVM unit tests.
 */
public class ConfigTransfer {
    public static final String APP_ID = "yingshicang2026";
    public static final int SCHEMA_VERSION = 1;

    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static final Set<String> SOURCE_STRING_KEYS = new HashSet<>(Arrays.asList(
            HawkConfig.API_URL,
            HawkConfig.HOME_API,
            HawkConfig.LIVE_URL,
            HawkConfig.EPG_URL,
            HawkConfig.PROXY_SERVER
    ));

    private static final Set<String> SOURCE_LIST_KEYS = new HashSet<>(Arrays.asList(
            HawkConfig.API_HISTORY,
            HawkConfig.LIVE_HISTORY,
            HawkConfig.EPG_HISTORY
    ));

    private static final Set<String> SETTING_KEYS = new HashSet<>(Arrays.asList(
            HawkConfig.PLAY_TYPE,
            HawkConfig.PLAY_RENDER,
            HawkConfig.PLAY_SCALE,
            HawkConfig.IJK_CODEC,
            HawkConfig.DOH_URL,
            HawkConfig.PLAY_BUFFER_THREADS,
            HawkConfig.VIDEO_PURIFY,
            HawkConfig.LIVE_PLAYER_TYPE
    ));

    private static final Set<Integer> ALLOWED_PLAY_TYPES = new HashSet<>(Arrays.asList(0, 1, 2, 3, 10, 11, 12));
    private static final Set<Integer> ALLOWED_BUFFER_THREADS = new HashSet<>(Arrays.asList(0, 2, 4, 6, 8));
    private static final Set<Integer> ALLOWED_LIVE_PLAYER_TYPES = new HashSet<>(Arrays.asList(-1, 0, 1, 2, 3));

    public static class ValidationResult {
        public final boolean valid;
        public final List<String> errors;
        public final Map<String, Object> valuesToWrite;

        public ValidationResult(boolean valid, List<String> errors, Map<String, Object> valuesToWrite) {
            this.valid = valid;
            this.errors = errors;
            this.valuesToWrite = valuesToWrite;
        }
    }

    public static String exportCurrentJson() {
        JsonObject root = new JsonObject();
        root.addProperty("app", APP_ID);
        root.addProperty("version", SCHEMA_VERSION);
        root.addProperty("exportedAt", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(new Date()));

        JsonObject sources = new JsonObject();
        sources.addProperty(HawkConfig.API_URL, Hawk.get(HawkConfig.API_URL, ""));
        sources.add(HawkConfig.API_HISTORY, toJsonArray(Hawk.get(HawkConfig.API_HISTORY, new ArrayList<String>())));
        sources.addProperty(HawkConfig.HOME_API, Hawk.get(HawkConfig.HOME_API, ""));
        sources.addProperty(HawkConfig.LIVE_URL, Hawk.get(HawkConfig.LIVE_URL, ""));
        sources.add(HawkConfig.LIVE_HISTORY, toJsonArray(Hawk.get(HawkConfig.LIVE_HISTORY, new ArrayList<String>())));
        sources.addProperty(HawkConfig.EPG_URL, Hawk.get(HawkConfig.EPG_URL, ""));
        sources.add(HawkConfig.EPG_HISTORY, toJsonArray(Hawk.get(HawkConfig.EPG_HISTORY, new ArrayList<String>())));
        sources.addProperty(HawkConfig.PROXY_SERVER, Hawk.get(HawkConfig.PROXY_SERVER, ""));
        root.add("sources", sources);

        JsonObject settings = new JsonObject();
        settings.addProperty(HawkConfig.PLAY_TYPE, Hawk.get(HawkConfig.PLAY_TYPE, 2));
        settings.addProperty(HawkConfig.PLAY_RENDER, Hawk.get(HawkConfig.PLAY_RENDER, 1));
        settings.addProperty(HawkConfig.PLAY_SCALE, Hawk.get(HawkConfig.PLAY_SCALE, 0));
        settings.addProperty(HawkConfig.IJK_CODEC, Hawk.get(HawkConfig.IJK_CODEC, "硬解码"));
        settings.addProperty(HawkConfig.DOH_URL, Hawk.get(HawkConfig.DOH_URL, 0));
        settings.addProperty(HawkConfig.PLAY_BUFFER_THREADS, Hawk.get(HawkConfig.PLAY_BUFFER_THREADS, 4));
        settings.addProperty(HawkConfig.VIDEO_PURIFY, Hawk.get(HawkConfig.VIDEO_PURIFY, true));
        settings.addProperty(HawkConfig.LIVE_PLAYER_TYPE, Hawk.get(HawkConfig.LIVE_PLAYER_TYPE, -1));
        root.add("settings", settings);

        return PRETTY_GSON.toJson(root);
    }

    private static JsonArray toJsonArray(List<String> list) {
        JsonArray arr = new JsonArray();
        if (list != null) {
            for (String item : list) {
                if (item != null) arr.add(item);
            }
        }
        return arr;
    }

    public static ValidationResult validateAndParse(String jsonText) {
        List<String> errors = new ArrayList<>();
        Map<String, Object> parsed = new HashMap<>();

        if (jsonText == null || jsonText.trim().isEmpty()) {
            errors.add("配置内容为空");
            return new ValidationResult(false, errors, parsed);
        }

        JsonObject root;
        try {
            JsonElement el = JsonParser.parseString(jsonText);
            if (!el.isJsonObject()) {
                errors.add("根节点必须是 JSON 对象");
                return new ValidationResult(false, errors, parsed);
            }
            root = el.getAsJsonObject();
        } catch (Throwable t) {
            errors.add("JSON 语法错误: " + t.getMessage());
            return new ValidationResult(false, errors, parsed);
        }

        JsonElement appEl = root.get("app");
        if (appEl == null || !appEl.isJsonPrimitive() || !APP_ID.equals(appEl.getAsString())) {
            errors.add("app 字段不匹配，期望为 " + APP_ID);
        }

        JsonElement verEl = root.get("version");
        Integer ver = asExactInt(verEl);
        if (ver == null || ver != SCHEMA_VERSION) {
            errors.add("version 不支持，期望为 " + SCHEMA_VERSION);
        }

        JsonElement sourcesEl = root.get("sources");
        if (sourcesEl != null) {
            if (!sourcesEl.isJsonObject()) {
                errors.add("sources 必须是对象");
            } else {
                validateSources(sourcesEl.getAsJsonObject(), parsed, errors);
            }
        }

        JsonElement settingsEl = root.get("settings");
        if (settingsEl != null) {
            if (!settingsEl.isJsonObject()) {
                errors.add("settings 必须是对象");
            } else {
                validateSettings(settingsEl.getAsJsonObject(), parsed, errors);
            }
        }

        if (sourcesEl == null && settingsEl == null) {
            errors.add("缺少 sources 或 settings 字段");
        }

        return new ValidationResult(errors.isEmpty(), errors, parsed);
    }

    private static void validateSources(JsonObject sources, Map<String, Object> out, List<String> errors) {
        for (Map.Entry<String, JsonElement> entry : sources.entrySet()) {
            String key = entry.getKey();
            JsonElement val = entry.getValue();
            if (SOURCE_STRING_KEYS.contains(key)) {
                if (val == null || !val.isJsonPrimitive() || !val.getAsJsonPrimitive().isString()) {
                    errors.add("sources." + key + " 必须是字符串");
                } else {
                    out.put(key, val.getAsString());
                }
            } else if (SOURCE_LIST_KEYS.contains(key)) {
                if (val == null || !val.isJsonArray()) {
                    errors.add("sources." + key + " 必须是字符串数组");
                } else {
                    ArrayList<String> list = new ArrayList<>();
                    boolean ok = true;
                    for (JsonElement item : val.getAsJsonArray()) {
                        if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                            ok = false;
                            break;
                        }
                        list.add(item.getAsString());
                    }
                    if (!ok) {
                        errors.add("sources." + key + " 的每个元素都必须是字符串");
                    } else {
                        out.put(key, list);
                    }
                }
            } else {
                errors.add("sources 包含不支持的字段: " + key);
            }
        }
    }

    private static void validateSettings(JsonObject settings, Map<String, Object> out, List<String> errors) {
        for (Map.Entry<String, JsonElement> entry : settings.entrySet()) {
            String key = entry.getKey();
            JsonElement val = entry.getValue();
            if (!SETTING_KEYS.contains(key)) {
                errors.add("settings 包含不支持的字段: " + key);
                continue;
            }
            if (HawkConfig.VIDEO_PURIFY.equals(key)) {
                if (val == null || !val.isJsonPrimitive() || !val.getAsJsonPrimitive().isBoolean()) {
                    errors.add("settings." + key + " 必须是布尔值");
                } else {
                    out.put(key, val.getAsBoolean());
                }
            } else if (HawkConfig.IJK_CODEC.equals(key)) {
                if (val == null || !val.isJsonPrimitive() || !val.getAsJsonPrimitive().isString()
                        || val.getAsString().trim().isEmpty()) {
                    errors.add("settings." + key + " 必须是非空字符串");
                } else {
                    out.put(key, val.getAsString());
                }
            } else {
                Integer intVal = asExactInt(val);
                if (intVal == null) {
                    errors.add("settings." + key + " 必须是整数");
                    continue;
                }
                if (HawkConfig.PLAY_TYPE.equals(key) && !ALLOWED_PLAY_TYPES.contains(intVal)) {
                    errors.add("settings.play_type 越界: " + intVal);
                } else if (HawkConfig.PLAY_RENDER.equals(key) && (intVal < 0 || intVal > 1)) {
                    errors.add("settings.play_render 必须为 0 或 1");
                } else if (HawkConfig.PLAY_SCALE.equals(key) && (intVal < 0 || intVal > 5)) {
                    errors.add("settings.play_scale 必须在 0~5 之间");
                } else if (HawkConfig.DOH_URL.equals(key) && (intVal < 0 || intVal > 5)) {
                    errors.add("settings.doh_url 必须在 0~5 之间");
                } else if (HawkConfig.PLAY_BUFFER_THREADS.equals(key) && !ALLOWED_BUFFER_THREADS.contains(intVal)) {
                    errors.add("settings.play_buffer_threads 必须为 0/2/4/6/8");
                } else if (HawkConfig.LIVE_PLAYER_TYPE.equals(key) && !ALLOWED_LIVE_PLAYER_TYPES.contains(intVal)) {
                    errors.add("settings.live_player_type 越界: " + intVal);
                } else {
                    out.put(key, intVal);
                }
            }
        }
    }

    private static Integer asExactInt(JsonElement el) {
        if (el == null || !el.isJsonPrimitive()) return null;
        JsonPrimitive p = el.getAsJsonPrimitive();
        if (!p.isNumber()) return null;
        double d = p.getAsDouble();
        if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) return null;
        if (d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) return null;
        return (int) d;
    }

    /**
     * Validates and atomically writes all whitelisted keys to Hawk.
     */
    public static ValidationResult importJson(String jsonText) {
        ValidationResult res = validateAndParse(jsonText);
        if (!res.valid) {
            return res;
        }
        for (Map.Entry<String, Object> entry : res.valuesToWrite.entrySet()) {
            Hawk.put(entry.getKey(), entry.getValue());
        }
        return res;
    }
}
