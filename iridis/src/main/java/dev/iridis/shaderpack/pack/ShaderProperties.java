package dev.iridis.shaderpack.pack;

import dev.rhodium.nativebridge.MetalConst;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Parsed representation of OptiFine/Iris {@code shaders.properties}, {@code block.properties},
 * {@code entity.properties}, and {@code item.properties}, including Iris-spec conditional
 * {@code #if}/{@code #ifdef}/{@code #ifndef}/{@code #elif}/{@code #else}/{@code #endif}
 * preprocessing over pack option defines.
 */
public final class ShaderProperties {
    /** Iris optional/required feature flags natively supported by Iridis on Apple Silicon Metal 3.2. */
    public static final Set<String> SUPPORTED_IRIS_FEATURES = Set.of(
        "COMPUTE_SHADERS",
        "CUSTOM_IMAGES",
        "SSBO",
        "ENTITY_TRANSLUCENT",
        "REVERSED_CULLING",
        "BLOCK_EMISSION_ATTRIBUTE",
        "PER_BUFFER_BLENDING",
        "SEPARATE_HARDWARE_SAMPLERS"
    );

    public record BlockStateRule(int id, Map<String, String> requiredProperties) {}

    public record CustomUniformDecl(String name, String type, boolean exportedUniform, String expression) {}

    public record CustomImageDecl(
        String imageName,
        String samplerName,
        int metalFormat,
        String glslFormat,
        boolean clearEachFrame,
        boolean relative,
        int dimensions,
        int sizeX,
        int sizeY,
        int sizeZ,
        float relScaleX,
        float relScaleY
    ) {
        public boolean hasSampler() {
            return samplerName != null && !samplerName.isEmpty()
                && !"none".equalsIgnoreCase(samplerName) && !"null".equalsIgnoreCase(samplerName);
        }
    }

    public record BufferObjectDecl(int index, long sizeBytes, boolean clearEachFrame) {}

    private final Map<String, String> raw = new LinkedHashMap<>();
    private final Map<String, String> evaluatedMacros = new LinkedHashMap<>();
    private final Set<String> enabledIrisFeatures = new LinkedHashSet<>();
    private final Map<String, CustomImageDecl> customImages = new LinkedHashMap<>();
    private final Map<Integer, BufferObjectDecl> bufferObjects = new LinkedHashMap<>();
    private final List<CustomUniformDecl> customUniformDecls = new ArrayList<>();
    private final Map<String, Map<String, String>> profiles = new LinkedHashMap<>();
    private final Map<String, Integer> blockIds = new LinkedHashMap<>();
    private final Map<String, List<BlockStateRule>> blockRules = new LinkedHashMap<>();
    private final Map<String, Integer> entityIds = new LinkedHashMap<>();
    private final Map<String, Integer> itemIds = new LinkedHashMap<>();

    public static ShaderProperties parse(
        String shadersPropsText,
        String blockPropsText,
        String entityPropsText,
        String itemPropsText
    ) {
        return parse(shadersPropsText, blockPropsText, entityPropsText, itemPropsText, Map.of());
    }

    public static ShaderProperties parse(
        String shadersPropsText,
        String blockPropsText,
        String entityPropsText,
        String itemPropsText,
        Map<String, String> macros
    ) {
        ShaderProperties props = new ShaderProperties();
        if (shadersPropsText != null) {
            props.parseShadersProperties(shadersPropsText, macros);
        }
        if (blockPropsText != null) {
            parseIdMap(blockPropsText, "block.", props.blockIds, props.blockRules, macros);
        }
        if (entityPropsText != null) {
            parseIdMap(entityPropsText, "entity.", props.entityIds, null, macros);
        }
        if (itemPropsText != null) {
            parseIdMap(itemPropsText, "item.", props.itemIds, null, macros);
        }
        return props;
    }

    private void parseShadersProperties(String text, Map<String, String> initialMacros) {
        Map<String, String> env = new LinkedHashMap<>();
        if (initialMacros != null) env.putAll(initialMacros);

        // Conditional block state stack: [parentActive, thisBranchActive, anyBranchTaken]
        Deque<boolean[]> stack = new ArrayDeque<>();
        StringBuilder logicalLine = new StringBuilder();
        for (String line : text.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) continue;

            if (trimmed.startsWith("#")) {
                String dir = trimmed.substring(1).stripLeading();
                if (dir.startsWith("if ") || dir.startsWith("if(")) {
                    boolean parent = isActive(stack);
                    boolean cond = parent && evalCondition(dir.substring(2).strip(), env);
                    stack.push(new boolean[] { parent, cond, cond });
                } else if (dir.startsWith("ifdef ")) {
                    boolean parent = isActive(stack);
                    String sym = firstToken(dir.substring(6).strip());
                    boolean cond = parent && isDefined(sym, env);
                    stack.push(new boolean[] { parent, cond, cond });
                } else if (dir.startsWith("ifndef ")) {
                    boolean parent = isActive(stack);
                    String sym = firstToken(dir.substring(7).strip());
                    boolean cond = parent && !isDefined(sym, env);
                    stack.push(new boolean[] { parent, cond, cond });
                } else if (dir.startsWith("elif ") || dir.startsWith("elif(")) {
                    if (!stack.isEmpty()) {
                        boolean[] top = stack.peek();
                        if (top[0] && !top[2]) {
                            boolean cond = evalCondition(dir.substring(4).strip(), env);
                            top[1] = cond;
                            top[2] = cond;
                        } else {
                            top[1] = false;
                        }
                    }
                } else if (dir.equals("else") || dir.startsWith("else ") || dir.startsWith("else\t") || dir.startsWith("else/")) {
                    if (!stack.isEmpty()) {
                        boolean[] top = stack.peek();
                        top[1] = top[0] && !top[2];
                        top[2] = true;
                    }
                } else if (dir.equals("endif") || dir.startsWith("endif ") || dir.startsWith("endif\t") || dir.startsWith("endif/")) {
                    if (!stack.isEmpty()) stack.pop();
                } else if (dir.startsWith("define ") && isActive(stack)) {
                    String rest = stripLineComment(dir.substring(7).strip());
                    String[] parts = rest.split("\\s+", 2);
                    if (parts.length > 0 && !parts[0].isEmpty()) {
                        env.put(parts[0], parts.length > 1 ? parts[1].strip() : "1");
                    }
                } else if (dir.startsWith("undef ") && isActive(stack)) {
                    String sym = firstToken(dir.substring(6).strip());
                    env.remove(sym);
                }
                continue;
            }

            if (!isActive(stack)) {
                logicalLine.setLength(0);
                continue;
            }

            if (trimmed.endsWith("\\")) {
                logicalLine.append(trimmed, 0, trimmed.length() - 1).append(' ');
                continue;
            }
            logicalLine.append(trimmed);
            String full = logicalLine.toString().strip();
            logicalLine.setLength(0);

            int eq = full.indexOf('=');
            if (eq <= 0) continue;
            String key = full.substring(0, eq).strip();
            String val = full.substring(eq + 1).strip();
            raw.put(key, val);

            if (key.equals("iris.features.optional") || key.equals("iris.features.required")) {
                for (String tok : stripLineComment(val).strip().split("\\s+")) {
                    if (tok.isEmpty()) continue;
                    String feat = tok.strip().toUpperCase();
                    if (SUPPORTED_IRIS_FEATURES.contains(feat)) {
                        enabledIrisFeatures.add(feat);
                        env.put("IRIS_FEATURE_" + feat, "1");
                    }
                }
            } else if (key.startsWith("image.")) {
                String imgName = key.substring("image.".length()).strip();
                CustomImageDecl decl = parseCustomImageDecl(imgName, stripLineComment(val).strip(), env);
                if (decl != null) {
                    customImages.put(imgName, decl);
                }
            } else if (key.startsWith("bufferObject.")) {
                String idxStr = key.substring("bufferObject.".length()).strip();
                try {
                    int idx = Integer.parseInt(idxStr);
                    String[] toks = stripLineComment(val).strip().split("\\s+");
                    if (idx >= 0 && toks.length >= 1 && !toks[0].isEmpty()) {
                        long sizeBytes = Math.max(16L, Math.round(evalNumber(toks[0], env, 0.0)));
                        boolean clear = toks.length >= 2 && "true".equalsIgnoreCase(toks[1]);
                        bufferObjects.put(idx, new BufferObjectDecl(idx, sizeBytes, clear));
                    }
                } catch (NumberFormatException ignored) {
                    // Ignore malformed bufferObject index.
                }
            } else if (key.startsWith("profile.")) {
                String profileName = key.substring("profile.".length());
                profiles.put(profileName, parseProfileOptions(val));
            } else if (key.startsWith("uniform.") || key.startsWith("variable.")) {
                boolean isUniform = key.startsWith("uniform.");
                String rest = key.substring(isUniform ? "uniform.".length() : "variable.".length());
                int dot = rest.indexOf('.');
                if (dot > 0 && dot + 1 < rest.length()) {
                    String uType = rest.substring(0, dot).strip().toLowerCase();
                    String uName = rest.substring(dot + 1).strip();
                    customUniformDecls.add(new CustomUniformDecl(uName, uType, isUniform, val));
                }
            }
        }
        evaluatedMacros.putAll(env);
    }

    private static CustomImageDecl parseCustomImageDecl(String imageName, String value, Map<String, String> env) {
        if (imageName.isEmpty() || value.isEmpty()) return null;
        String[] toks = value.split("\\s+");
        // Iris spec: image.<name> = <samplerName> <pixelFormat> <internalFormat> <pixelType> <clear> <relative> <w> [h] [d]
        if (toks.length < 7) return null;
        String samplerName = toks[0].strip();
        String internalFmtTok = toks[2].strip();
        int metalFormat = ShaderDirectives.parseOptiFineFormat(internalFmtTok);
        String glslFormat = ShaderDirectives.canonicalGlslImageFormat(internalFmtTok);
        boolean clearEachFrame = "true".equalsIgnoreCase(toks[4]);
        boolean relative = "true".equalsIgnoreCase(toks[5]);

        int dims;
        int sx = 1, sy = 1, sz = 1;
        float rx = 1.0f, ry = 1.0f;
        if (toks.length >= 9) {
            dims = 3;
            sx = Math.max(1, (int) Math.round(evalNumber(toks[6], env, 1.0)));
            sy = Math.max(1, (int) Math.round(evalNumber(toks[7], env, 1.0)));
            sz = Math.max(1, (int) Math.round(evalNumber(toks[8], env, 1.0)));
            relative = false; // 3D images are always absolute voxel grids
        } else if (toks.length == 8) {
            dims = 2;
            if (relative) {
                rx = Math.clamp((float) evalNumber(toks[6], env, 1.0), 0.05f, 4.0f);
                ry = Math.clamp((float) evalNumber(toks[7], env, 1.0), 0.05f, 4.0f);
            } else {
                sx = Math.max(1, (int) Math.round(evalNumber(toks[6], env, 1.0)));
                sy = Math.max(1, (int) Math.round(evalNumber(toks[7], env, 1.0)));
            }
        } else {
            dims = 1;
            if (relative) {
                rx = Math.clamp((float) evalNumber(toks[6], env, 1.0), 0.05f, 4.0f);
            } else {
                sx = Math.max(1, (int) Math.round(evalNumber(toks[6], env, 1.0)));
            }
        }
        return new CustomImageDecl(
            imageName, samplerName, metalFormat, glslFormat, clearEachFrame, relative,
            dims, sx, sy, sz, rx, ry
        );
    }

    private static double evalNumber(String expr, Map<String, String> env, double fallback) {
        try {
            return new ExprParser(expr, env).parseOr();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static boolean isActive(Deque<boolean[]> stack) {
        return stack.isEmpty() || stack.peek()[1];
    }

    private static boolean isDefined(String sym, Map<String, String> env) {
        String v = env.get(sym);
        return v != null && !"false".equalsIgnoreCase(v);
    }

    private static String firstToken(String s) {
        String clean = stripLineComment(s).strip();
        int sp = 0;
        while (sp < clean.length() && !Character.isWhitespace(clean.charAt(sp))) sp++;
        return clean.substring(0, sp);
    }

    private static String stripLineComment(String s) {
        int idx = s.indexOf("//");
        return idx >= 0 ? s.substring(0, idx) : s;
    }

    private static boolean evalCondition(String expr, Map<String, String> env) {
        try {
            return new ExprParser(stripLineComment(expr), env).parseOr() != 0.0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static final class ExprParser {
        private final String s;
        private final Map<String, String> env;
        private int pos;

        ExprParser(String s, Map<String, String> env) {
            this.s = s;
            this.env = env;
        }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }

        private boolean match(String op) {
            skipWs();
            if (s.startsWith(op, pos)) {
                pos += op.length();
                return true;
            }
            return false;
        }

        double parseOr() {
            double v = parseAnd();
            while (match("||")) {
                double r = parseAnd();
                v = (v != 0.0 || r != 0.0) ? 1.0 : 0.0;
            }
            return v;
        }

        private double parseAnd() {
            double v = parseEq();
            while (match("&&")) {
                double r = parseEq();
                v = (v != 0.0 && r != 0.0) ? 1.0 : 0.0;
            }
            return v;
        }

        private double parseEq() {
            double v = parseRel();
            while (true) {
                if (match("==")) v = Math.abs(v - parseRel()) < 1e-6 ? 1.0 : 0.0;
                else if (match("!=")) v = Math.abs(v - parseRel()) >= 1e-6 ? 1.0 : 0.0;
                else break;
            }
            return v;
        }

        private double parseRel() {
            double v = parseAdd();
            while (true) {
                if (match("<=")) v = v <= parseAdd() ? 1.0 : 0.0;
                else if (match(">=")) v = v >= parseAdd() ? 1.0 : 0.0;
                else if (match("<")) v = v < parseAdd() ? 1.0 : 0.0;
                else if (match(">")) v = v > parseAdd() ? 1.0 : 0.0;
                else break;
            }
            return v;
        }

        private double parseAdd() {
            double v = parseMul();
            while (true) {
                if (match("+")) v += parseMul();
                else if (match("-")) v -= parseMul();
                else break;
            }
            return v;
        }

        private double parseMul() {
            double v = parseUnary();
            while (true) {
                if (match("*")) v *= parseUnary();
                else if (match("/")) {
                    double d = parseUnary();
                    v = Math.abs(d) > 1e-9 ? v / d : 0.0;
                } else break;
            }
            return v;
        }

        private double parseUnary() {
            skipWs();
            if (match("!")) return parseUnary() == 0.0 ? 1.0 : 0.0;
            if (match("-")) return -parseUnary();
            if (match("+")) return parseUnary();
            return parsePrimary();
        }

        private double parsePrimary() {
            skipWs();
            if (match("(")) {
                double v = parseOr();
                match(")");
                return v;
            }
            int start = pos;
            if (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) {
                while (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.' || s.charAt(pos) == 'f' || s.charAt(pos) == 'F')) pos++;
                String tok = s.substring(start, pos).replace("f", "").replace("F", "");
                try { return Double.parseDouble(tok); } catch (NumberFormatException e) { return 0.0; }
            }
            if (pos < s.length() && (Character.isLetter(s.charAt(pos)) || s.charAt(pos) == '_')) {
                while (pos < s.length() && (Character.isLetterOrDigit(s.charAt(pos)) || s.charAt(pos) == '_')) pos++;
                String id = s.substring(start, pos);
                if ("defined".equals(id)) {
                    skipWs();
                    boolean paren = match("(");
                    skipWs();
                    int s2 = pos;
                    while (pos < s.length() && (Character.isLetterOrDigit(s.charAt(pos)) || s.charAt(pos) == '_')) pos++;
                    String sym = s.substring(s2, pos);
                    if (paren) match(")");
                    return isDefined(sym, env) ? 1.0 : 0.0;
                }
                if ("true".equalsIgnoreCase(id)) return 1.0;
                if ("false".equalsIgnoreCase(id)) return 0.0;
                String val = env.get(id);
                if (val == null || "false".equalsIgnoreCase(val)) return 0.0;
                if ("true".equalsIgnoreCase(val) || val.isEmpty()) return 1.0;
                try { return Double.parseDouble(val.replace("f", "").replace("F", "")); }
                catch (NumberFormatException e) { return 1.0; }
            }
            return 0.0;
        }
    }

    private static Map<String, String> parseProfileOptions(String value) {
        Map<String, String> opts = new LinkedHashMap<>();
        for (String token : value.split("\\s+")) {
            if (token.isEmpty()) continue;
            if (token.startsWith("!")) {
                opts.put(token.substring(1), "false");
            } else if (token.contains("=")) {
                int i = token.indexOf('=');
                opts.put(token.substring(0, i), token.substring(i + 1));
            } else if (token.contains(":")) {
                int i = token.indexOf(':');
                opts.put(token.substring(0, i), token.substring(i + 1));
            } else if (!token.startsWith("profile.")) {
                opts.put(token, "true");
            }
        }
        return Collections.unmodifiableMap(opts);
    }

    private static void parseIdMap(
        String text,
        String prefix,
        Map<String, Integer> target,
        Map<String, List<BlockStateRule>> rulesOut,
        Map<String, String> initialMacros
    ) {
        Map<String, String> env = new LinkedHashMap<>();
        if (initialMacros != null) env.putAll(initialMacros);
        Deque<boolean[]> stack = new ArrayDeque<>();
        StringBuilder logicalLine = new StringBuilder();

        for (String line : text.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) continue;

            if (trimmed.startsWith("#")) {
                String dir = trimmed.substring(1).stripLeading();
                if (dir.startsWith("if ") || dir.startsWith("if(")) {
                    boolean parent = isActive(stack);
                    boolean cond = parent && evalCondition(dir.substring(2).strip(), env);
                    stack.push(new boolean[] { parent, cond, cond });
                } else if (dir.startsWith("ifdef ")) {
                    boolean parent = isActive(stack);
                    String sym = firstToken(dir.substring(6).strip());
                    boolean cond = parent && isDefined(sym, env);
                    stack.push(new boolean[] { parent, cond, cond });
                } else if (dir.startsWith("ifndef ")) {
                    boolean parent = isActive(stack);
                    String sym = firstToken(dir.substring(7).strip());
                    boolean cond = parent && !isDefined(sym, env);
                    stack.push(new boolean[] { parent, cond, cond });
                } else if (dir.startsWith("elif ") || dir.startsWith("elif(")) {
                    if (!stack.isEmpty()) {
                        boolean[] top = stack.peek();
                        if (top[0] && !top[2]) {
                            boolean cond = evalCondition(dir.substring(4).strip(), env);
                            top[1] = cond;
                            top[2] = cond;
                        } else {
                            top[1] = false;
                        }
                    }
                } else if (dir.equals("else") || dir.startsWith("else ") || dir.startsWith("else\t") || dir.startsWith("else/")) {
                    if (!stack.isEmpty()) {
                        boolean[] top = stack.peek();
                        top[1] = top[0] && !top[2];
                        top[2] = true;
                    }
                } else if (dir.equals("endif") || dir.startsWith("endif ") || dir.startsWith("endif\t") || dir.startsWith("endif/")) {
                    if (!stack.isEmpty()) stack.pop();
                } else if (dir.startsWith("define ") && isActive(stack)) {
                    String rest = stripLineComment(dir.substring(7).strip());
                    String[] parts = rest.split("\\s+", 2);
                    if (parts.length > 0 && !parts[0].isEmpty()) {
                        env.put(parts[0], parts.length > 1 ? parts[1].strip() : "1");
                    }
                }
                continue;
            }
            if (!isActive(stack)) {
                logicalLine.setLength(0);
                continue;
            }
            if (trimmed.endsWith("\\")) {
                logicalLine.append(trimmed, 0, trimmed.length() - 1).append(' ');
                continue;
            }
            logicalLine.append(trimmed);
            String full = logicalLine.toString().strip();
            logicalLine.setLength(0);

            int eq = full.indexOf('=');
            if (eq <= 0) continue;
            String key = full.substring(0, eq).strip();
            if (!key.startsWith(prefix)) continue;
            try {
                int id = Integer.parseInt(key.substring(prefix.length()).strip());
                String rhs = full.substring(eq + 1).strip();
                for (String entry : rhs.split("\\s+")) {
                    if (entry.isEmpty()) continue;
                    String[] tokens = entry.split(":");
                    String namespace = "minecraft";
                    String blockName;
                    int propStartIdx;
                    if (tokens.length >= 2 && !tokens[1].contains("=")) {
                        namespace = tokens[0];
                        blockName = tokens[1];
                        propStartIdx = 2;
                    } else {
                        blockName = tokens[0];
                        propStartIdx = 1;
                    }
                    String fqName = namespace + ":" + blockName;
                    Map<String, String> reqProps = Map.of();
                    if (propStartIdx < tokens.length) {
                        Map<String, String> pm = new LinkedHashMap<>();
                        for (int i = propStartIdx; i < tokens.length; i++) {
                            int peq = tokens[i].indexOf('=');
                            if (peq > 0) {
                                pm.put(tokens[i].substring(0, peq), tokens[i].substring(peq + 1));
                            }
                        }
                        if (!pm.isEmpty()) reqProps = Collections.unmodifiableMap(pm);
                    }
                    if (reqProps.isEmpty()) {
                        target.putIfAbsent(fqName, id);
                        target.putIfAbsent(entry, id);
                    } else {
                        target.putIfAbsent(entry, id);
                    }
                    if (rulesOut != null) {
                        rulesOut.computeIfAbsent(fqName, k -> new ArrayList<>())
                            .add(new BlockStateRule(id, reqProps));
                    }
                }
            } catch (NumberFormatException ignored) {
                // Skip malformed numeric IDs leniently like Iris/OptiFine.
            }
        }
    }

    public String get(String key, String fallback) {
        return raw.getOrDefault(key, fallback);
    }

    public boolean getBoolean(String key, boolean fallback) {
        String v = raw.get(key);
        if (v == null) return fallback;
        return "true".equalsIgnoreCase(v) || "on".equalsIgnoreCase(v) || "1".equals(v);
    }

    /**
     * Evaluates OptiFine/Iris {@code program.<name>.enabled = <expr>} directives, supporting both
     * literal booleans ({@code true}/{@code false}) and macro boolean expressions such as
     * {@code TRANSLUCENT_ENTITIES && IS_IRIS} or {@code TAA_UPSCALING}.
     */
    public boolean isProgramEnabled(String key, boolean fallback) {
        String v = raw.get(key);
        if (v == null || v.isBlank()) return fallback;
        String s = stripLineComment(v).strip();
        if ("true".equalsIgnoreCase(s) || "on".equalsIgnoreCase(s) || "1".equals(s)) return true;
        if ("false".equalsIgnoreCase(s) || "off".equalsIgnoreCase(s) || "0".equals(s)) return false;
        return evalCondition(s, evaluatedMacros);
    }

    public List<CustomUniformDecl> customUniformDecls() {
        return Collections.unmodifiableList(customUniformDecls);
    }

    public Set<String> enabledIrisFeatures() {
        return Collections.unmodifiableSet(enabledIrisFeatures);
    }

    public Map<String, CustomImageDecl> customImages() {
        return Collections.unmodifiableMap(customImages);
    }

    public CustomImageDecl customImage(String imageName) {
        return customImages.get(imageName);
    }

    public Map<Integer, BufferObjectDecl> bufferObjects() {
        return Collections.unmodifiableMap(bufferObjects);
    }

    public boolean separateAo() {
        return getBoolean("separateAo", false);
    }

    public boolean oldLighting() {
        String v = raw.get("oldLighting");
        if (v == null || "default".equalsIgnoreCase(v)) return true;
        return "true".equalsIgnoreCase(v) || "on".equalsIgnoreCase(v) || "1".equals(v);
    }

    public boolean cloudsEnabled() {
        return !"off".equalsIgnoreCase(get("clouds", "default"));
    }

    public boolean sunEnabled() {
        return getBoolean("sun", true);
    }

    public boolean moonEnabled() {
        return getBoolean("moon", true);
    }

    public boolean starsEnabled() {
        return getBoolean("stars", true);
    }

    public boolean shadowPlayerEnabled() {
        return getBoolean("shadowPlayer", true);
    }

    public boolean shadowEntitiesEnabled() {
        return getBoolean("shadowEntities", true);
    }

    public boolean shadowBlockEntitiesEnabled() {
        return getBoolean("shadowBlockEntities", true);
    }

    /**
     * Parses Iris/OptiFine {@code shadow.culling} ({@code reversed}, {@code false}/{@code off},
     * or default {@code true}/{@code advanced}) into a Metal cull mode for solid shadow casters.
     */
    public int shadowSolidCullMode() {
        String v = raw.get("shadow.culling");
        if (v == null) return MetalConst.CULL_BACK;
        String s = v.strip().toLowerCase();
        if (s.equals("reversed")) return MetalConst.CULL_FRONT;
        if (s.equals("false") || s.equals("off")) return MetalConst.CULL_NONE;
        return MetalConst.CULL_BACK;
    }

    /**
     * Parses {@code scale.<passName>} (e.g. {@code scale.composite4 = 0.4} or {@code 0.5 0.5})
     * returning {@code [scaleX, scaleY]} in {@code (0.05, 1.0]}.
     */
    public float[] passViewportScale(String passName) {
        if (passName == null) return new float[] { 1.0f, 1.0f };
        String v = raw.get("scale." + passName);
        if (v == null || v.isBlank()) return new float[] { 1.0f, 1.0f };
        String[] toks = v.strip().split("\\s+");
        try {
            float sx = Math.clamp(Float.parseFloat(toks[0]), 0.05f, 1.0f);
            float sy = toks.length >= 2 ? Math.clamp(Float.parseFloat(toks[1]), 0.05f, 1.0f) : sx;
            return new float[] { sx, sy };
        } catch (NumberFormatException e) {
            return new float[] { 1.0f, 1.0f };
        }
    }

    /**
     * Resolves Iris/OptiFine per-attachment blend specs ({@code blend.<stage>} and
     * {@code blend.<stage>.colortex<N>}) into a packed 5-int-per-attachment array
     * {@code [enabled, srcRgb, dstRgb, srcAlpha, dstAlpha]} for {@code MetalRenderPipeline}.
     */
    public int[] resolvePerAttachmentBlend(String stageName, int[] drawBuffers, int defaultBlendMode) {
        int count = Math.min(8, Math.max(1, drawBuffers != null ? drawBuffers.length : 1));
        int[] out = new int[count * 5];

        int[] base = defaultBlendTuple(defaultBlendMode);
        if (stageName != null) {
            String stageSpec = raw.get("blend." + stageName);
            if (stageSpec != null) {
                int[] parsed = parseBlendTuple(stageSpec);
                if (parsed != null) base = parsed;
            }
        }

        for (int i = 0; i < count; i++) {
            int colIdx = (drawBuffers != null && i < drawBuffers.length && drawBuffers[i] >= 0) ? drawBuffers[i] : 0;
            int[] att = base;
            if (stageName != null) {
                String ov = raw.get("blend." + stageName + ".colortex" + colIdx);
                if (ov != null) {
                    int[] parsed = parseBlendTuple(ov);
                    if (parsed != null) att = parsed;
                }
            }
            System.arraycopy(att, 0, out, i * 5, 5);
        }
        return out;
    }

    private static int[] defaultBlendTuple(int blendMode) {
        if (blendMode == 2) { // BLEND_ADDITIVE
            return new int[] { 1, MetalConst.BLEND_SRC_ALPHA, MetalConst.BLEND_ONE, MetalConst.BLEND_ZERO, MetalConst.BLEND_ONE };
        }
        if (blendMode == 1) { // BLEND_ALPHA
            return new int[] { 1, MetalConst.BLEND_SRC_ALPHA, MetalConst.BLEND_ONE_MINUS_SRC_ALPHA, MetalConst.BLEND_ONE, MetalConst.BLEND_ONE_MINUS_SRC_ALPHA };
        }
        return new int[] { 0, 0, 0, 0, 0 };
    }

    private static int[] parseBlendTuple(String spec) {
        String s = spec.strip();
        if (s.equalsIgnoreCase("off") || s.equalsIgnoreCase("false")) {
            return new int[] { 0, 0, 0, 0, 0 };
        }
        String[] toks = s.split("\\s+");
        if (toks.length >= 4) {
            int sr = parseBlendFactor(toks[0]);
            int dr = parseBlendFactor(toks[1]);
            int sa = parseBlendFactor(toks[2]);
            int da = parseBlendFactor(toks[3]);
            if (sr >= 0 && dr >= 0 && sa >= 0 && da >= 0) {
                return new int[] { 1, sr, dr, sa, da };
            }
        } else if (toks.length == 2) {
            int sr = parseBlendFactor(toks[0]);
            int dr = parseBlendFactor(toks[1]);
            if (sr >= 0 && dr >= 0) {
                return new int[] { 1, sr, dr, sr, dr };
            }
        }
        return null;
    }

    private static int parseBlendFactor(String token) {
        return switch (token.toUpperCase()) {
            case "ZERO", "0" -> MetalConst.BLEND_ZERO;
            case "ONE", "1" -> MetalConst.BLEND_ONE;
            case "SRC_COLOR" -> MetalConst.BLEND_SRC_COLOR;
            case "ONE_MINUS_SRC_COLOR" -> MetalConst.BLEND_ONE_MINUS_SRC_COLOR;
            case "DST_COLOR" -> MetalConst.BLEND_DST_COLOR;
            case "ONE_MINUS_DST_COLOR" -> MetalConst.BLEND_ONE_MINUS_DST_COLOR;
            case "SRC_ALPHA" -> MetalConst.BLEND_SRC_ALPHA;
            case "ONE_MINUS_SRC_ALPHA" -> MetalConst.BLEND_ONE_MINUS_SRC_ALPHA;
            case "DST_ALPHA" -> MetalConst.BLEND_DST_ALPHA;
            case "ONE_MINUS_DST_ALPHA" -> MetalConst.BLEND_ONE_MINUS_DST_ALPHA;
            default -> -1;
        };
    }

    public Map<String, String> rawProperties() {
        return Collections.unmodifiableMap(raw);
    }

    public Map<String, Map<String, String>> profiles() {
        return Collections.unmodifiableMap(profiles);
    }

    public List<String> profileNames() {
        return List.copyOf(profiles.keySet());
    }

    public boolean hasScreenHierarchy() {
        String root = raw.get("screen");
        return root != null && !root.isBlank();
    }

    /**
     * Returns the ordered OptiFine/Iris menu tokens for {@code screen} (when {@code screenName} is
     * {@code null}/empty) or {@code screen.<screenName>}: {@code [SUBMENU]}, {@code <profile>},
     * {@code <empty>}, or an option identifier.
     */
    public List<String> screenElements(String screenName) {
        String key = (screenName == null || screenName.isEmpty()) ? "screen" : "screen." + screenName;
        String val = raw.get(key);
        if (val == null || val.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String tok : val.strip().split("\\s+")) {
            if (!tok.isEmpty()) out.add(tok);
        }
        return out;
    }

    /** Detects which named profile matches the current effective option values, or {@code null} for Custom. */
    public String detectActiveProfile(Map<String, ShaderOption> options, Map<String, String> overrides) {
        if (profiles.isEmpty()) return null;
        for (var entry : profiles.entrySet()) {
            Map<String, String> target = entry.getValue();
            if (target.isEmpty()) continue;
            boolean match = true;
            for (var kv : target.entrySet()) {
                String k = kv.getKey();
                String expected = kv.getValue();
                ShaderOption opt = options != null ? options.get(k) : null;
                String defVal = opt != null ? opt.defaultValue() : "";
                String actual = (overrides != null && overrides.containsKey(k)) ? overrides.get(k) : defVal;
                if (!valuesEquivalent(actual, expected)) {
                    match = false;
                    break;
                }
            }
            if (match) return entry.getKey();
        }
        return null;
    }

    private static boolean valuesEquivalent(String a, String b) {
        if (a == null || b == null) return false;
        if (a.equalsIgnoreCase(b)) return true;
        try {
            return Math.abs(Double.parseDouble(a) - Double.parseDouble(b)) < 1e-4;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    public int blockId(String blockId, int defaultId) {
        Integer exact = blockIds.get(blockId);
        if (exact != null) return exact;
        if (blockId != null && !blockId.contains(":")) {
            Integer ns = blockIds.get("minecraft:" + blockId);
            if (ns != null) return ns;
        }
        return defaultId;
    }

    /** Matches a fully-qualified block key (e.g. {@code "minecraft:oak_leaves"}) and state properties. */
    public int resolveBlockId(String fqBlockName, Map<String, String> stateProperties, int defaultId) {
        List<BlockStateRule> rules = blockRules.get(fqBlockName);
        if (rules == null || rules.isEmpty()) {
            return blockId(fqBlockName, defaultId);
        }
        int fallbackId = defaultId;
        for (BlockStateRule rule : rules) {
            Map<String, String> req = rule.requiredProperties();
            if (req.isEmpty()) {
                if (fallbackId == defaultId) fallbackId = rule.id();
                continue;
            }
            if (stateProperties != null && !stateProperties.isEmpty()) {
                boolean match = true;
                for (var e : req.entrySet()) {
                    if (!e.getValue().equals(stateProperties.get(e.getKey()))) {
                        match = false;
                        break;
                    }
                }
                if (match) return rule.id();
            }
        }
        return fallbackId;
    }

    public int entityId(String entityId, int defaultId) {
        return entityIds.getOrDefault(entityId, defaultId);
    }

    public int itemId(String itemId, int defaultId) {
        return itemIds.getOrDefault(itemId, defaultId);
    }

    public int mappedBlockCount() {
        return blockIds.size();
    }
}
