package com.rox.controller;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Loads compact per-app navigation playbooks from {@code assets/app_playbooks.json} once
 * and returns a short prompt hint (<= 350 chars) ONLY for an explicitly referenced app/alias
 * in the user's command or the active foreground package.
 */
final class AppPlaybookStore {
    private static final String ASSET_NAME = "app_playbooks.json";
    static final int MAX_HINT_CHARS = 350;
    static final String BADGE_FULL_AI = "Full AI";
    static final String BADGE_LAUNCH_DPAD = "Launch & D-Pad";

    static final class Entry {
        final String pkg;
        final String name;
        final List<String> aliases;
        final String navStyle;
        final boolean uiDumpReliable;
        final String searchFlow;
        final String navigationHints;
        final List<String> deepLinks;
        final String formattedHint;

        Entry(String pkg, String name, List<String> aliases, String navStyle,
              boolean uiDumpReliable, String searchFlow, String navigationHints,
              List<String> deepLinks, String formattedHint) {
            this.pkg = pkg;
            this.name = name;
            this.aliases = aliases;
            this.navStyle = navStyle;
            this.uiDumpReliable = uiDumpReliable;
            this.searchFlow = searchFlow;
            this.navigationHints = navigationHints;
            this.deepLinks = deepLinks;
            this.formattedHint = formattedHint;
        }
    }

    private static volatile Map<String, Entry> cached;

    private AppPlaybookStore() {}

    static String hintFor(Context ctx, String fgPkg, String userText) {
        if (ctx == null) return "";
        return hintFor(fgPkg, userText, loadOnce(ctx));
    }

    /** Single source of truth for whether a package has a curated playbook in app_playbooks.json. */
    static boolean hasPlaybook(Context ctx, String pkg) {
        if (ctx == null) return false;
        return hasPlaybook(pkg, loadOnce(ctx));
    }

    static boolean hasPlaybook(String pkg, Map<String, Entry> map) {
        if (pkg == null || map == null || map.isEmpty()) return false;
        return map.containsKey(pkg.trim().toLowerCase(Locale.US));
    }

    static boolean isBlindPlaybook(Context ctx, String pkg) {
        if (ctx == null) return false;
        return isBlindPlaybook(pkg, loadOnce(ctx));
    }

    static boolean isBlindPlaybook(String pkg, Map<String, Entry> map) {
        if (pkg == null || map == null || map.isEmpty()) return false;
        Entry e = map.get(pkg.trim().toLowerCase(Locale.US));
        return e != null && !e.uiDumpReliable;
    }

    /** Pure-Java badge resolver: "Full AI" when a curated non-blind playbook exists, else "Launch & D-Pad". */
    static String resolveAiBadge(boolean hasPlaybook, boolean isBlindApp) {
        return (hasPlaybook && !isBlindApp) ? BADGE_FULL_AI : BADGE_LAUNCH_DPAD;
    }

    static String badgeFor(Context ctx, String pkg) {
        if (ctx == null) return BADGE_LAUNCH_DPAD;
        return badgeFor(pkg, loadOnce(ctx));
    }

    static String badgeFor(String pkg, Map<String, Entry> map) {
        if (pkg == null || map == null || map.isEmpty()) return BADGE_LAUNCH_DPAD;
        Entry e = map.get(pkg.trim().toLowerCase(Locale.US));
        if (e == null) return BADGE_LAUNCH_DPAD;
        return resolveAiBadge(true, !e.uiDumpReliable);
    }

    static String hintFor(String fgPkg, String userText, Map<String, Entry> map) {
        if (map == null || map.isEmpty()) return "";
        // Prefer an explicit package/alias mention in userText (longest match wins) so
        // commands like "open browser" on Home return net.mrowser instead of Rox Launcher.
        String q = userText == null ? "" : userText.trim().toLowerCase(Locale.US);
        if (!q.isEmpty()) {
            Entry best = null;
            int bestLen = 0;
            for (Entry e : map.values()) {
                String pkgLower = e.pkg.toLowerCase(Locale.US);
                if (q.contains(pkgLower) && pkgLower.length() > bestLen) {
                    best = e;
                    bestLen = pkgLower.length();
                }
                for (String alias : e.aliases) {
                    if (containsAliasWord(q, alias) && alias.length() > bestLen) {
                        best = e;
                        bestLen = alias.length();
                    }
                }
            }
            if (best != null && !best.formattedHint.isEmpty()) {
                return best.formattedHint;
            }
        }
        String fg = fgPkg == null ? "" : fgPkg.trim().toLowerCase(Locale.US);
        if (!fg.isEmpty()) {
            Entry exact = map.get(fg);
            if (exact != null && !exact.formattedHint.isEmpty()) {
                return exact.formattedHint;
            }
        }
        return "";
    }

    private static boolean containsAliasWord(String haystack, String alias) {
        if (alias == null || alias.isEmpty()) return false;
        int from = 0;
        while (from <= haystack.length() - alias.length()) {
            int idx = haystack.indexOf(alias, from);
            if (idx < 0) return false;
            boolean leftOk = idx == 0 || !Character.isLetterOrDigit(haystack.charAt(idx - 1));
            int end = idx + alias.length();
            boolean rightOk = end >= haystack.length() || !Character.isLetterOrDigit(haystack.charAt(end));
            if (leftOk && rightOk) return true;
            from = idx + 1;
        }
        return false;
    }

    private static Map<String, Entry> loadOnce(Context ctx) {
        Map<String, Entry> local = cached;
        if (local != null) return local;
        synchronized (AppPlaybookStore.class) {
            if (cached != null) return cached;
            try (InputStream is = ctx.getApplicationContext().getAssets().open(ASSET_NAME);
                 ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
                String raw = new String(bo.toByteArray(), StandardCharsets.UTF_8);
                cached = parsePlaybooksJson(raw);
            } catch (Exception ignored) {
                cached = Collections.emptyMap();
            }
            return cached;
        }
    }

    static Map<String, Entry> parsePlaybooksJson(String raw) {
        Map<String, Entry> out = new LinkedHashMap<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        try {
            JSONObject root = new JSONObject(raw);
            JSONObject pb = root.optJSONObject("playbooks");
            if (pb == null) return out;
            Iterator<String> keys = pb.keys();
            while (keys.hasNext()) {
                String rawPkg = keys.next();
                if (rawPkg == null || rawPkg.trim().isEmpty()) continue;
                String pkg = rawPkg.trim();
                JSONObject obj = pb.optJSONObject(rawPkg);
                if (obj == null) continue;

                String name = cleanInline(obj.optString("name", ""));
                String navStyle = cleanInline(obj.optString("nav_style", ""));
                boolean hasUiFlag = obj.has("ui_dump_reliable");
                boolean uiReliable = obj.optBoolean("ui_dump_reliable", true);
                String searchFlow = cleanInline(obj.optString("search_flow", ""));
                String navHints = cleanInline(obj.optString("navigation_hints", ""));
                String legacyHint = cleanInline(obj.optString("hint", ""));

                List<String> aliases = new ArrayList<>();
                JSONArray aliasArr = obj.optJSONArray("aliases");
                if (aliasArr != null) {
                    for (int i = 0; i < aliasArr.length(); i++) {
                        String a = cleanInline(aliasArr.optString(i, "")).toLowerCase(Locale.US);
                        if (!a.isEmpty()) aliases.add(a);
                    }
                }
                List<String> deepLinks = new ArrayList<>();
                JSONArray dlArr = obj.optJSONArray("deep_links");
                if (dlArr != null) {
                    for (int i = 0; i < dlArr.length(); i++) {
                        String d = cleanInline(dlArr.optString(i, ""));
                        if (!d.isEmpty()) deepLinks.add(d);
                    }
                }

                String formatted = formatHint(pkg, name, navStyle, hasUiFlag, uiReliable,
                        searchFlow, navHints, deepLinks, legacyHint);
                if (formatted.isEmpty()) continue;

                out.put(pkg.toLowerCase(Locale.US), new Entry(
                        pkg, name,
                        Collections.unmodifiableList(aliases),
                        navStyle, uiReliable, searchFlow, navHints,
                        Collections.unmodifiableList(deepLinks),
                        formatted));
            }
        } catch (Exception ignored) {
        }
        return Collections.unmodifiableMap(out);
    }

    private static String formatHint(String pkg, String name, String navStyle,
                                     boolean hasUiFlag, boolean uiReliable,
                                     String searchFlow, String navHints,
                                     List<String> deepLinks, String legacyHint) {
        if (!legacyHint.isEmpty() && navStyle.isEmpty() && searchFlow.isEmpty() && navHints.isEmpty()) {
            return clamp(pkg + ": " + legacyHint, MAX_HINT_CHARS);
        }
        StringBuilder sb = new StringBuilder();
        sb.append(pkg);
        if (!name.isEmpty() && !name.equalsIgnoreCase(pkg)) {
            sb.append(" (").append(name).append(')');
        }
        if (!navStyle.isEmpty() || hasUiFlag) {
            sb.append(" [");
            if (!navStyle.isEmpty()) sb.append(navStyle);
            if (hasUiFlag) {
                if (!navStyle.isEmpty()) sb.append(", ");
                sb.append("ui=").append(uiReliable ? "ok" : "unreliable");
            }
            sb.append(']');
        }
        if (!searchFlow.isEmpty()) sb.append(" search: ").append(searchFlow);
        if (!navHints.isEmpty()) sb.append(" nav: ").append(navHints);
        if (!deepLinks.isEmpty()) {
            sb.append(" links: ");
            for (int i = 0; i < Math.min(3, deepLinks.size()); i++) {
                if (i > 0) sb.append(',');
                sb.append(deepLinks.get(i));
            }
        }
        return clamp(sb.toString(), MAX_HINT_CHARS);
    }

    private static String cleanInline(String raw) {
        if (raw == null) return "";
        return raw.replace('\n', ' ').replace('\r', ' ').replaceAll("\\s+", " ").trim();
    }

    private static String clamp(String s, int maxLen) {
        String t = cleanInline(s);
        if (t.length() <= maxLen) return t;
        return t.substring(0, maxLen).trim();
    }
}
