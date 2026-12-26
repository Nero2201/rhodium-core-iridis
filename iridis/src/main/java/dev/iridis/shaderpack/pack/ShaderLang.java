package dev.iridis.shaderpack.pack;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parses OptiFine/Iris {@code shaders/lang/*.lang} localization files to supply human-readable
 * option labels, value names, profile labels, submenu titles, and hover tooltips.
 */
public final class ShaderLang {
    public static final ShaderLang EMPTY = new ShaderLang(Map.of());

    private final Map<String, String> entries;

    private ShaderLang(Map<String, String> entries) {
        this.entries = Collections.unmodifiableMap(entries);
    }

    public static ShaderLang parse(String baseEnUsText, String localeOverrideText) {
        Map<String, String> map = new LinkedHashMap<>();
        if (baseEnUsText != null) {
            parseInto(baseEnUsText, map);
        }
        if (localeOverrideText != null) {
            parseInto(localeOverrideText, map);
        }
        return map.isEmpty() ? EMPTY : new ShaderLang(map);
    }

    private static void parseInto(String text, Map<String, String> out) {
        for (String line : text.split("\\R")) {
            String trimmedStart = line.stripLeading();
            if (trimmedStart.isEmpty() || trimmedStart.startsWith("#") || trimmedStart.startsWith("//")) continue;
            int eq = trimmedStart.indexOf('=');
            if (eq <= 0) continue;
            String key = trimmedStart.substring(0, eq).strip();
            // Preserve significant leading/trailing spaces in .lang values (e.g. "suffix.shadowDistance= Blocks")
            String val = trimmedStart.substring(eq + 1);
            if (key.endsWith(".comment")) {
                val = val.strip().replace("\\n", "\n");
            }
            out.put(key, val);
        }
    }

    public String raw(String key) {
        return entries.get(key);
    }

    public String optionLabel(String optName) {
        String s = entries.get("option." + optName);
        return (s != null && !s.isEmpty()) ? s : prettifyId(optName);
    }

    public String optionComment(String optName) {
        String s = entries.get("option." + optName + ".comment");
        return (s != null && !s.isBlank()) ? s : null;
    }

    public String valueLabel(ShaderOption opt, String value) {
        if (opt == null) return value != null ? value : "";
        String key = "value." + opt.name() + "." + value;
        String mapped = entries.get(key);
        if (mapped == null && opt.kind() == ShaderOption.Kind.BOOLEAN_DEFINE) {
            mapped = "true".equalsIgnoreCase(value)
                ? entries.get("value." + opt.name() + ".true")
                : entries.get("value." + opt.name() + ".false");
        }
        String core;
        if (mapped != null) {
            core = mapped;
        } else if (opt.kind() == ShaderOption.Kind.BOOLEAN_DEFINE) {
            core = "true".equalsIgnoreCase(value) ? "§aON" : "§7OFF";
        } else {
            core = value != null ? value : "";
        }
        String prefix = entries.getOrDefault("prefix." + opt.name(), "");
        String suffix = entries.getOrDefault("suffix." + opt.name(), "");
        return prefix + core + suffix;
    }

    public String screenTitle(String screenName) {
        String s = entries.get("screen." + screenName);
        return (s != null && !s.isEmpty()) ? s : prettifyId(screenName);
    }

    public String screenComment(String screenName) {
        String s = entries.get("screen." + screenName + ".comment");
        return (s != null && !s.isBlank()) ? s : null;
    }

    public String profileLabel(String profileName) {
        if (profileName == null || profileName.isEmpty()) return "§7Custom";
        String s = entries.get("profile." + profileName);
        return (s != null && !s.isEmpty()) ? s : prettifyId(profileName);
    }

    public String profileComment() {
        String s = entries.get("profile.comment");
        return (s != null && !s.isBlank()) ? s : null;
    }

    public static String prettifyId(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String cleaned = raw.replace("_DEFINE", "").replace("_SETTINGS", "");
        String[] words = cleaned.replace('_', ' ').trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String w : words) {
            if (w.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append(' ');
            if (w.length() <= 3 && w.equals(w.toUpperCase())
                && (w.equals("AO") || w.equals("PBR") || w.equals("POM") || w.equals("TAA")
                    || w.equals("SSR") || w.equals("HDR") || w.equals("RGB") || w.equals("FOV")
                    || w.equals("DOF") || w.equals("FPS") || w.equals("RP") || w.equals("FX"))) {
                sb.append(w);
            } else {
                sb.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1).toLowerCase());
            }
        }
        return sb.toString();
    }
}
