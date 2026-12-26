package dev.iridis.shaderpack.pack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Loads an Iris/OptiFine-format shaderpack from a {@code .zip} archive or directory, resolves
 * dimension roots ({@code world0}, {@code world-1}, {@code world1}, legacy root), expands
 * {@code #include} trees, parses {@code shaders.properties}, and discovers active programs and options.
 */
public final class ShaderPack {
    private static final Pattern INCLUDE_PATTERN = Pattern.compile("(?m)^[ \\t]*#include\\s+\"([^\"]+)\"[^\\r\\n]*");
    private static final Pattern OPTION_DEFINE = Pattern.compile(
        "(?m)^[ \\t]*(//[ \\t]*)?#define[ \\t]+([A-Z][A-Z0-9_]+)(?:[ \\t]+([^/\\r\\n]+?))?[ \\t]*(?://[ \\t]*(.*))?$"
    );
    private static final Pattern OPTION_CONST = Pattern.compile(
        "(?m)^[ \\t]*const[ \\t]+(?:int|float|bool)[ \\t]+([A-Za-z][A-Za-z0-9_]+)[ \\t]*=[ \\t]*([^;\\r\\n]+?);[ \\t]*//[ \\t]*\\[([^\\]]+)\\]"
    );

    public record ProgramSources(
        String name,
        String vertexSource,
        String fragmentSource,
        String computeSource
    ) {
        public boolean isCompute() {
            return computeSource != null && !computeSource.isEmpty();
        }
    }

    private final String name;
    private final Path sourcePath;
    private final Map<String, String> textFiles;
    private final Map<String, byte[]> binaryFiles;
    private final ShaderProperties properties;
    private final Map<String, ShaderOption> options;

    private ShaderPack(
        String name,
        Path sourcePath,
        Map<String, String> textFiles,
        Map<String, byte[]> binaryFiles,
        ShaderProperties properties,
        Map<String, ShaderOption> options
    ) {
        this.name = name;
        this.sourcePath = sourcePath;
        this.textFiles = Collections.unmodifiableMap(textFiles);
        this.binaryFiles = Collections.unmodifiableMap(binaryFiles);
        this.properties = properties;
        this.options = Collections.unmodifiableMap(options);
    }

    public static ShaderPack load(Path path) throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        Map<String, byte[]> binaries = new LinkedHashMap<>();
        String packName = path.getFileName() != null ? path.getFileName().toString() : "unnamed";

        if (Files.isDirectory(path)) {
            try (var stream = Files.walk(path)) {
                stream.filter(Files::isRegularFile).forEach(file -> {
                    String rel = normalizeEntry(path.relativize(file).toString());
                    try {
                        if (isTextAsset(rel)) {
                            files.put(rel, Files.readString(file, StandardCharsets.UTF_8));
                        } else if (isImageAsset(rel)) {
                            binaries.put(rel, Files.readAllBytes(file));
                        }
                    } catch (IOException ignored) {
                        // Ignore unreadable entries.
                    }
                });
            }
        } else if (Files.isRegularFile(path)) {
            try (ZipFile zip = new ZipFile(path.toFile())) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (entry.isDirectory()) continue;
                    String rel = normalizeEntry(entry.getName());
                    if (isTextAsset(rel)) {
                        byte[] bytes = zip.getInputStream(entry).readAllBytes();
                        files.put(rel, new String(bytes, StandardCharsets.UTF_8));
                    } else if (isImageAsset(rel)) {
                        binaries.put(rel, zip.getInputStream(entry).readAllBytes());
                    }
                }
            }
        } else {
            throw new IOException("Shaderpack path does not exist: " + path);
        }

        // Normalize zips that wrap shaders/ inside a single top-level folder.
        String prefix = findWrapperPrefix(files);
        Map<String, String> normalized = stripPrefix(files, prefix);
        Map<String, byte[]> normalizedBins = stripPrefix(binaries, prefix);
        return fromInMemoryFiles(packName, path, normalized, normalizedBins);
    }

    /** Creates an in-memory shaderpack (ideal for unit tests and synthesized shaders). */
    public static ShaderPack fromInMemoryFiles(String name, Path sourcePath, Map<String, String> rawFiles) {
        return fromInMemoryFiles(name, sourcePath, rawFiles, Map.of());
    }

    public static ShaderPack fromInMemoryFiles(
        String name, Path sourcePath, Map<String, String> rawFiles, Map<String, byte[]> rawBinaries
    ) {
        Map<String, String> files = new LinkedHashMap<>();
        for (var e : rawFiles.entrySet()) {
            files.put(normalizeEntry(e.getKey()), e.getValue());
        }
        Map<String, byte[]> bins = new LinkedHashMap<>();
        for (var e : rawBinaries.entrySet()) {
            bins.put(normalizeEntry(e.getKey()), e.getValue());
        }
        Map<String, ShaderOption> discovered = discoverOptions(files);
        Map<String, String> defaultMacros = buildPropertyMacros(discovered, Map.of());
        ShaderProperties props = ShaderProperties.parse(
            files.get("shaders/shaders.properties"),
            files.get("shaders/block.properties"),
            files.get("shaders/entity.properties"),
            files.get("shaders/item.properties"),
            defaultMacros
        );
        return new ShaderPack(name, sourcePath, files, bins, props, discovered);
    }

    /** Re-evaluates {@code shaders.properties} conditionals with the supplied user option overrides. */
    public ShaderProperties evaluateProperties(Map<String, String> optionOverrides) {
        if (optionOverrides == null || optionOverrides.isEmpty()) {
            return properties;
        }
        return ShaderProperties.parse(
            textFiles.get("shaders/shaders.properties"),
            textFiles.get("shaders/block.properties"),
            textFiles.get("shaders/entity.properties"),
            textFiles.get("shaders/item.properties"),
            buildPropertyMacros(options, optionOverrides)
        );
    }

    private static Map<String, String> buildPropertyMacros(
        Map<String, ShaderOption> options,
        Map<String, String> overrides
    ) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("MC_VERSION", "260400");
        m.put("MC_GL_VERSION", "460");
        m.put("MC_GLSL_VERSION", "460");
        // Intentionally omit MC_OS_MAC: shaderpacks check MC_OS_MAC exclusively to disable
        // compute shaders, 3D custom images, and SSBOs on Apple's legacy OpenGL 4.1 driver.
        // Iridis executes natively on Apple Metal 3.2 with full compute + 1D/2D/3D storage + SSBO support!
        m.put("MC_GL_ARB_compute_shader", "1");
        m.put("MC_GL_ARB_shader_image_load_store", "1");
        m.put("MC_GL_EXT_shader_image_load_store", "1");
        m.put("MC_GL_ARB_shader_storage_buffer_object", "1");
        m.put("MC_GL_ARB_shading_language_packing", "1");
        m.put("MC_GL_ARB_gpu_shader5", "1");
        m.put("IS_IRIS", "1");
        m.put("IRIDIS_METAL", "1");
        for (ShaderOption opt : options.values()) {
            if (!"false".equalsIgnoreCase(opt.defaultValue())) {
                m.put(opt.name(), opt.defaultValue());
            }
        }
        if (overrides != null) {
            for (var e : overrides.entrySet()) {
                if ("false".equalsIgnoreCase(e.getValue())) {
                    m.remove(e.getKey());
                } else {
                    m.put(e.getKey(), e.getValue());
                }
            }
        }
        return m;
    }

    private static String findWrapperPrefix(Map<String, String> files) {
        boolean hasDirectShaders = files.keySet().stream().anyMatch(k -> k.startsWith("shaders/"));
        if (hasDirectShaders) return null;
        for (String k : files.keySet()) {
            int idx = k.indexOf("/shaders/");
            if (idx > 0) {
                return k.substring(0, idx + 1);
            }
        }
        return null;
    }

    private static <V> Map<String, V> stripPrefix(Map<String, V> map, String prefix) {
        if (prefix == null || map.isEmpty()) return map;
        Map<String, V> stripped = new LinkedHashMap<>();
        for (var e : map.entrySet()) {
            String k = e.getKey();
            stripped.put(k.startsWith(prefix) ? k.substring(prefix.length()) : k, e.getValue());
        }
        return stripped;
    }

    private static boolean isImageAsset(String rel) {
        String lower = rel.toLowerCase();
        return lower.endsWith(".png") || lower.endsWith(".raw");
    }

    private static boolean isTextAsset(String rel) {
        String lower = rel.toLowerCase();
        return lower.endsWith(".vsh") || lower.endsWith(".fsh") || lower.endsWith(".gsh")
            || lower.endsWith(".csh") || lower.endsWith(".glsl") || lower.endsWith(".inc")
            || lower.endsWith(".properties") || lower.endsWith(".lang") || lower.endsWith(".txt");
    }

    private static String normalizeEntry(String raw) {
        String s = raw.replace('\\', '/');
        while (s.startsWith("/")) s = s.substring(1);
        return s;
    }

    private static Map<String, ShaderOption> discoverOptions(Map<String, String> files) {
        Map<String, ShaderOption> out = new LinkedHashMap<>();
        for (var entry : files.entrySet()) {
            String path = entry.getKey();
            if (!path.startsWith("shaders/")) continue;
            if (path.endsWith(".properties") || path.endsWith(".lang")) continue;
            Matcher m = OPTION_DEFINE.matcher(entry.getValue());
            while (m.find()) {
                boolean commented = m.group(1) != null;
                String optName = m.group(2);
                String val = m.group(3) != null ? m.group(3).strip() : "";
                String comment = m.group(4) != null ? m.group(4).strip() : "";
                if (optName.startsWith("MC_") || optName.endsWith("_INCLUDED")) continue;

                ShaderOption.Kind kind;
                String defaultVal;
                List<String> allowed = List.of();
                if (commented || val.isEmpty()) {
                    kind = ShaderOption.Kind.BOOLEAN_DEFINE;
                    defaultVal = commented ? "false" : "true";
                    allowed = List.of("false", "true");
                } else {
                    kind = ShaderOption.Kind.VALUE_DEFINE;
                    defaultVal = val;
                    int lb = comment.indexOf('[');
                    int rb = comment.indexOf(']', lb + 1);
                    if (lb >= 0 && rb > lb) {
                        List<String> parsed = new ArrayList<>();
                        for (String tok : comment.substring(lb + 1, rb).strip().split("\\s+")) {
                            if (!tok.isEmpty()) parsed.add(tok);
                        }
                        allowed = parsed;
                    }
                }
                out.putIfAbsent(optName, new ShaderOption(optName, kind, defaultVal, allowed, comment));
            }
            Matcher cm = OPTION_CONST.matcher(entry.getValue());
            while (cm.find()) {
                String optName = cm.group(1);
                String defaultVal = cm.group(2).strip();
                List<String> parsed = new ArrayList<>();
                for (String tok : cm.group(3).strip().split("\\s+")) {
                    if (!tok.isEmpty()) parsed.add(tok);
                }
                if (!parsed.isEmpty()) {
                    out.putIfAbsent(optName, new ShaderOption(optName, ShaderOption.Kind.CONST_VALUE, defaultVal, parsed, ""));
                }
            }
        }
        return out;
    }

    /** Loads {@code shaders/lang/en_us.lang} plus an optional locale override (e.g. {@code de_de}). */
    public ShaderLang loadLang(String localeCode) {
        String base = findLangFile("en_us");
        String override = (localeCode != null && !localeCode.isBlank() && !"en_us".equalsIgnoreCase(localeCode))
            ? findLangFile(localeCode)
            : null;
        return ShaderLang.parse(base, override);
    }

    private String findLangFile(String localeCode) {
        String target = "shaders/lang/" + localeCode.toLowerCase() + ".lang";
        for (var e : textFiles.entrySet()) {
            if (e.getKey().equalsIgnoreCase(target)) {
                return e.getValue();
            }
        }
        return null;
    }

    public String name() { return name; }
    public Path sourcePath() { return sourcePath; }
    public ShaderProperties properties() { return properties; }
    public Map<String, ShaderOption> options() { return options; }
    public Map<String, String> textFiles() { return textFiles; }
    public Map<String, byte[]> binaryFiles() { return binaryFiles; }

    public byte[] findBinaryAsset(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) return null;
        String norm = normalizeEntry(relativePath);
        byte[] exact = binaryFiles.get(norm);
        if (exact != null) return exact;
        if (!norm.startsWith("shaders/")) {
            return binaryFiles.get("shaders/" + norm);
        }
        return null;
    }

    /**
     * Discovers all active shader programs for the requested dimension ({@code "world0"},
     * {@code "world-1"}, {@code "world1"}, or {@code ""}) with recursive {@code #include} expansion
     * and legacy root fallback.
     */
    public Map<String, ProgramSources> resolveDimensionPrograms(String dimensionFolder) {
        return resolveDimensionPrograms(dimensionFolder, properties);
    }

    public Map<String, ProgramSources> resolveDimensionPrograms(String dimensionFolder, ShaderProperties activeProps) {
        ShaderProperties props = activeProps != null ? activeProps : properties;
        String dimPrefix = (dimensionFolder != null && !dimensionFolder.isEmpty())
            ? "shaders/" + dimensionFolder + "/"
            : "shaders/";

        Set<String> programNames = new LinkedHashSet<>();
        collectProgramNames(dimPrefix, programNames);
        if (!dimPrefix.equals("shaders/")) {
            collectProgramNames("shaders/", programNames);
        }

        Map<String, ProgramSources> resolved = new LinkedHashMap<>();
        for (String prog : programNames) {
            if (!ShaderStage.isKnownProgramName(prog)) continue;
            if (!props.isProgramEnabled("program." + prog + ".enabled", true)) continue;
            if (dimensionFolder != null && !dimensionFolder.isEmpty()
                && !props.isProgramEnabled("program." + dimensionFolder + "/" + prog + ".enabled", true)) {
                continue;
            }

            String vshPath = findShaderFile(dimPrefix, prog + ".vsh");
            String fshPath = findShaderFile(dimPrefix, prog + ".fsh");
            String cshPath = findShaderFile(dimPrefix, prog + ".csh");

            boolean hasGraphics = vshPath != null && fshPath != null;
            if (hasGraphics) {
                resolved.put(prog, new ProgramSources(prog, expandIncludes(vshPath), expandIncludes(fshPath), null));
            }
            if (cshPath != null) {
                String computeKey = hasGraphics ? (prog + ".csh") : prog;
                resolved.put(computeKey, new ProgramSources(computeKey, null, null, expandIncludes(cshPath)));
            }
        }

        // Synthesize a passthrough final stage if the pack omits final.vsh / final.fsh (OptiFine/Iris parity).
        if (!resolved.containsKey(ShaderStage.FINAL)) {
            resolved.put(ShaderStage.FINAL, new ProgramSources(
                ShaderStage.FINAL,
                """
                #version 120
                varying vec2 texcoord;
                void main() {
                    texcoord = gl_MultiTexCoord0.st;
                    gl_Position = ftransform();
                }
                """,
                """
                #version 120
                uniform sampler2D colortex0;
                varying vec2 texcoord;
                void main() {
                    gl_FragColor = texture2D(colortex0, texcoord);
                }
                """,
                null
            ));
        }

        return Collections.unmodifiableMap(resolved);
    }

    /**
     * Returns expanded fragment shader sources for dimension programs that exist in the pack but
     * were disabled via {@code program.*.enabled = false/<expr>}. OptiFine/Iris packs (such as
     * Bliss/Chocapic13 {@code composite5.fsh}) often store global {@code colortex*Format} and
     * {@code colortex*Clear} directives inside conditionally disabled passes!
     */
    public Map<String, String> resolveDisabledFragmentSources(String dimensionFolder, ShaderProperties activeProps) {
        ShaderProperties props = activeProps != null ? activeProps : properties;
        String dimPrefix = (dimensionFolder != null && !dimensionFolder.isEmpty())
            ? "shaders/" + dimensionFolder + "/"
            : "shaders/";

        Set<String> programNames = new LinkedHashSet<>();
        collectProgramNames(dimPrefix, programNames);
        if (!dimPrefix.equals("shaders/")) {
            collectProgramNames("shaders/", programNames);
        }

        Map<String, String> disabled = new LinkedHashMap<>();
        for (String prog : programNames) {
            if (!ShaderStage.isKnownProgramName(prog)) continue;
            boolean enabled = props.isProgramEnabled("program." + prog + ".enabled", true)
                && (dimensionFolder == null || dimensionFolder.isEmpty()
                    || props.isProgramEnabled("program." + dimensionFolder + "/" + prog + ".enabled", true));
            if (enabled) continue;
            String fshPath = findShaderFile(dimPrefix, prog + ".fsh");
            if (fshPath != null) {
                disabled.put(prog, expandIncludes(fshPath));
            }
        }
        return disabled;
    }

    private void collectProgramNames(String prefix, Set<String> out) {
        for (String path : textFiles.keySet()) {
            if (!path.startsWith(prefix)) continue;
            String rest = path.substring(prefix.length());
            if (rest.contains("/")) continue;
            int dot = rest.lastIndexOf('.');
            if (dot <= 0) continue;
            String ext = rest.substring(dot);
            if (ext.equals(".vsh") || ext.equals(".fsh") || ext.equals(".csh")) {
                out.add(rest.substring(0, dot));
            }
        }
    }

    private String findShaderFile(String dimPrefix, String fileName) {
        String p = dimPrefix + fileName;
        if (textFiles.containsKey(p)) return p;
        String rootP = "shaders/" + fileName;
        if (textFiles.containsKey(rootP)) return rootP;
        return null;
    }

    public String expandIncludes(String filePath) {
        return expandIncludes(filePath, new ArrayDeque<>());
    }

    private String expandIncludes(String filePath, Deque<String> stack) {
        String norm = normalizePath(filePath);
        if (stack.contains(norm)) {
            return "// skipped cyclic include: " + norm + "\n";
        }
        String src = textFiles.get(norm);
        if (src == null) {
            return "// missing include: " + norm + "\n";
        }
        stack.push(norm);
        try {
            String dir = norm.contains("/") ? norm.substring(0, norm.lastIndexOf('/') + 1) : "";
            Matcher m = INCLUDE_PATTERN.matcher(src);
            StringBuilder out = new StringBuilder(src.length() + 256);
            int last = 0;
            while (m.find()) {
                out.append(src, last, m.start());
                String inc = m.group(1).strip();
                String target;
                if (inc.startsWith("/")) {
                    String trimmed = inc.substring(1);
                    target = trimmed.startsWith("shaders/") ? trimmed : "shaders/" + trimmed;
                } else {
                    target = dir + inc;
                }
                out.append("// begin include ").append(target).append('\n');
                out.append(expandIncludes(target, stack));
                out.append("\n// end include ").append(target).append('\n');
                last = m.end();
            }
            out.append(src, last, src.length());
            return out.toString();
        } finally {
            stack.pop();
        }
    }

    private static String normalizePath(String p) {
        String[] parts = normalizeEntry(p).split("/");
        Deque<String> resolved = new ArrayDeque<>();
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) continue;
            if ("..".equals(part)) {
                if (!resolved.isEmpty()) resolved.removeLast();
            } else {
                resolved.addLast(part);
            }
        }
        return String.join("/", resolved);
    }
}
