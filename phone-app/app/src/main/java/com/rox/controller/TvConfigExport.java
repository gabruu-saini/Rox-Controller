package com.rox.controller;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.function.Predicate;

/** Read-only TV queries on explicit request. No preference dump, raw profiles, app names or hosts. */
final class TvConfigExport {
    private TvConfigExport() {}

    static String collect(Context context, TvApi api) throws JSONException {
        String host = api.getHost();
        TvBackupStore.RollbackSnapshot rollback = TvBackupStore.loadLatest(context);
        if (rollback != null && !host.equals(rollback.tvHost)) rollback = null;
        TvApi.ApiResponse state = api.state();
        JSONObject config = null;
        int apiLevel = 0;
        if (state.isOk()) {
            TvApi.ApiResponse layout = api.getTvConfig();
            if (layout.isOk()) config = layout.json.optJSONObject("config");
            TvApi.ApiResponse capabilities = api.settingsCapabilities();
            if (capabilities.isOk()) apiLevel = capabilities.json.optInt("androidApi", 0);
        }
        if (!host.equals(api.getHost())) throw new JSONException("TV changed");
        return snapshot(state.isOk() ? state.json : null, config, apiLevel, rollback,
                pkg -> AppPlaybookStore.BADGE_FULL_AI.equals(AppPlaybookStore.badgeFor(context, pkg)));
    }

    static String snapshot(JSONObject state, JSONObject config, int apiLevel,
                           TvBackupStore.RollbackSnapshot rollback, Predicate<String> fullAi) throws JSONException {
        String model = rollback == null ? "" : rollback.tvModel;
        JSONObject tv = new JSONObject()
                .put("model", model.matches("[A-Za-z0-9][A-Za-z0-9 ._()-]{0,47}") ? model : JSONObject.NULL)
                .put("android_api", apiLevel > 0 && apiLevel < 100 ? apiLevel : JSONObject.NULL)
                .put("launcher_version", DiagnosticLog.version(state == null ? null : state.optString("version")))
                .put("tvd_version", DiagnosticLog.version(state == null ? null : state.optString("tvdVersion")));

        JSONObject launcher = new JSONObject().put("available", config != null);
        if (config != null) {
            for (String key : new String[]{"columns", "dock_columns", "wallpaper_seconds"}) {
                if (config.opt(key) instanceof Integer) launcher.put(key, config.optInt(key));
            }
            for (String key : new String[]{"show_recently_watched", "use_wallpaper"}) {
                if (config.opt(key) instanceof Boolean) launcher.put(key, config.optBoolean(key));
            }
            JSONArray dock = config.optJSONArray("dock_packages");
            launcher.put("dock_count", dock == null ? JSONObject.NULL : dock.length());
        }

        JSONArray apps = state == null ? null : state.optJSONArray("apps");
        JSONObject ai = new JSONObject().put("apps_known", apps != null);
        if (apps != null) {
            int full = 0, basic = 0;
            for (int i = 0; i < apps.length(); i++) {
                JSONObject app = apps.optJSONObject(i);
                if (app == null || app.optString("pkg").isEmpty()) continue;
                if (fullAi.test(app.optString("pkg"))) full++;
                else basic++;
            }
            ai.put("has_full_ai", full > 0).put("full_ai_count", full).put("launch_and_dpad_count", basic);
        }

        JSONObject undo = new JSONObject().put("available", rollback != null);
        if (rollback != null) {
            undo.put("has_previous_layout", rollback.previousLauncherConfig != null)
                    .put("optional_installs", rollback.installedOptionalPackages.size())
                    .put("disabled_packages_recorded", rollback.disabledPackages.size());
        }
        JSONObject root = new JSONObject().put("schema_version", 1)
                .put("phone_version", BuildConfig.VERSION_NAME).put("tv", tv)
                .put("launcher", launcher).put("ai", ai).put("rollback", undo);
        return DiagnosticRedactor.redact(root.toString(2));
    }
}
