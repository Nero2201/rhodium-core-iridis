package dev.iridis.shaderpack.runtime;

import dev.iridis.shaderpack.pack.ShaderProperties;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Clean-room Apache-2.0 OptiFine/Iris {@code shaders.properties} custom uniform & variable
 * expression compiler and per-frame evaluator.
 *
 * <p>Compiles {@code variable.<type>.<name>=<expr>} and {@code uniform.<type>.<name>=<expr>}
 * declarations once at shaderpack load time into a lightweight AST and evaluates them in exact
 * declaration order every frame against {@link FrameUniforms}. Supports scalar and vector
 * ({@code float}/{@code int}/{@code bool}/{@code vec2}/{@code vec3}/{@code vec4}) types,
 * OptiFine column.row matrix element access (e.g. {@code gbufferProjection.1.1},
 * {@code shadowModelView.0.0}), stateful {@code smooth(...)} (2/3/4-arg), multi-branch
 * {@code if(...)}, {@code in(...)}, {@code equals(...)}, {@code between(...)}, standard math
 * functions, and standard {@code BIOME_*} constants.
 */
public final class CustomUniformEngine {
    private static final Logger LOGGER = LoggerFactory.getLogger("Iridis/CustomUniforms");

    private static final Map<String, Integer> BIOME_IDS = buildBiomeIdMap();

    private record CompiledEntry(
        String name,
        String type,
        boolean exportedUniform,
        Expr expr
    ) {}

    private static final class Val {
        int dim = 1;
        final float[] v = new float[4];

        Val setScalar(float s) {
            dim = 1;
            v[0] = s;
            v[1] = 0f;
            v[2] = 0f;
            v[3] = 0f;
            return this;
        }

        Val setVec(int d, float x, float y, float z, float w) {
            dim = d;
            v[0] = x;
            v[1] = y;
            v[2] = z;
            v[3] = w;
            return this;
        }

        float x() { return v[0]; }
    }

    private static final class SmoothState {
        boolean initialized;
        float value;
    }

    private final class EvalCtx {
        FrameUniforms u;
        final Map<String, float[]> locals = new HashMap<>();
        final Map<Integer, SmoothState> smoothBySite = new HashMap<>();
        final Map<Integer, SmoothState> smoothByExplicitId = new HashMap<>();

        float evalSmooth(int siteId, int explicitId, float target, float halfLifeUp, float halfLifeDown) {
            SmoothState st = explicitId >= 0
                ? smoothByExplicitId.computeIfAbsent(explicitId, k -> new SmoothState())
                : smoothBySite.computeIfAbsent(siteId, k -> new SmoothState());
            if (!st.initialized || !Float.isFinite(st.value)) {
                st.initialized = true;
                st.value = Float.isFinite(target) ? target : 0.0f;
                return st.value;
            }
            float hl = target >= st.value ? halfLifeUp : halfLifeDown;
            if (hl <= 1e-5f) {
                st.value = target;
            } else {
                float dt = Math.max(1e-4f, u.frameTime);
                float alpha = 1.0f - (float) Math.pow(0.5, dt / hl);
                st.value += (target - st.value) * alpha;
            }
            return st.value;
        }
    }

    @FunctionalInterface
    private interface Expr {
        void eval(EvalCtx ctx, Val out);
    }

    private final List<CompiledEntry> entries;
    private final EvalCtx ctx = new EvalCtx();
    private final Val scratchOut = new Val();

    private CustomUniformEngine(List<CompiledEntry> entries) {
        this.entries = entries;
    }

    public static CustomUniformEngine compile(ShaderProperties props) {
        if (props == null || props.customUniformDecls().isEmpty()) {
            return new CustomUniformEngine(List.of());
        }
        List<CompiledEntry> compiled = new ArrayList<>();
        int[] smoothSiteCounter = new int[] { 1 };
        for (var decl : props.customUniformDecls()) {
            String exprText = decl.expression();
            if (exprText == null || exprText.isBlank()) continue;
            // Strip trailing semicolons / line comments (e.g. `uniform.float.snowStorm = 0.0;`).
            int cm = exprText.indexOf("//");
            if (cm >= 0) exprText = exprText.substring(0, cm);
            exprText = exprText.strip();
            while (exprText.endsWith(";")) {
                exprText = exprText.substring(0, exprText.length() - 1).strip();
            }
            if (exprText.isEmpty()) continue;
            try {
                Expr parsed = new Parser(exprText, smoothSiteCounter).parseTop();
                compiled.add(new CompiledEntry(decl.name(), decl.type(), decl.exportedUniform(), parsed));
            } catch (RuntimeException e) {
                LOGGER.warn("Skipping malformed custom {} '{}': {}", decl.exportedUniform() ? "uniform" : "variable", decl.name(), e.getMessage());
            }
        }
        return new CustomUniformEngine(compiled);
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public int count() {
        return entries.size();
    }

    /** Evaluates all custom variables and uniforms for the current frame into {@code uniforms.customUniforms}. */
    public void evaluateInto(FrameUniforms uniforms) {
        if (entries.isEmpty() || uniforms == null) return;
        ctx.u = uniforms;
        ctx.locals.clear();
        for (CompiledEntry e : entries) {
            scratchOut.setScalar(0.0f);
            try {
                e.expr.eval(ctx, scratchOut);
            } catch (RuntimeException ignored) {
                scratchOut.setScalar(0.0f);
            }
            int d = expectedDim(e.type, scratchOut.dim);
            float[] arr = new float[d];
            for (int i = 0; i < d; i++) {
                float fv = scratchOut.v[i];
                if (!Float.isFinite(fv)) fv = 0.0f;
                if ("int".equals(e.type)) fv = (float) Math.floor(fv + 0.5f);
                else if ("bool".equals(e.type)) fv = fv != 0.0f ? 1.0f : 0.0f;
                arr[i] = fv;
            }
            ctx.locals.put(e.name, arr);
            if (e.exportedUniform) {
                uniforms.setCustomUniform(e.name, arr);
            }
        }
    }

    private static int expectedDim(String type, int evalDim) {
        return switch (type) {
            case "vec2", "ivec2", "bvec2" -> 2;
            case "vec3", "ivec3", "bvec3" -> 3;
            case "vec4", "ivec4", "bvec4" -> 4;
            default -> Math.max(1, Math.min(4, evalDim));
        };
    }

    /** Maps a Minecraft biome registry path (e.g. {@code "birch_forest"}) to its standard Iris/OptiFine biome ID. */
    public static int biomeIdForPath(String biomePath) {
        if (biomePath == null || biomePath.isEmpty()) return 1; // BIOME_PLAINS
        String key = "BIOME_" + biomePath.toUpperCase();
        Integer id = BIOME_IDS.get(key);
        return id != null ? id : 1;
    }

    private static Map<String, Integer> buildBiomeIdMap() {
        Map<String, Integer> m = new LinkedHashMap<>();
        // Standard OptiFine / Iris legacy + modern biome ID table
        m.put("BIOME_OCEAN", 0);
        m.put("BIOME_PLAINS", 1);
        m.put("BIOME_DESERT", 2);
        m.put("BIOME_WINDSWEPT_HILLS", 3);
        m.put("BIOME_EXTREME_HILLS", 3);
        m.put("BIOME_FOREST", 4);
        m.put("BIOME_TAIGA", 5);
        m.put("BIOME_SWAMP", 6);
        m.put("BIOME_SWAMPLAND", 6);
        m.put("BIOME_RIVER", 7);
        m.put("BIOME_NETHER_WASTES", 8);
        m.put("BIOME_THE_END", 9);
        m.put("BIOME_FROZEN_OCEAN", 10);
        m.put("BIOME_FROZEN_RIVER", 11);
        m.put("BIOME_SNOWY_PLAINS", 12);
        m.put("BIOME_SNOWY_TUNDRA", 12);
        m.put("BIOME_MUSHROOM_FIELDS", 14);
        m.put("BIOME_BEACH", 16);
        m.put("BIOME_JUNGLE", 21);
        m.put("BIOME_SPARSE_JUNGLE", 23);
        m.put("BIOME_DEEP_OCEAN", 24);
        m.put("BIOME_STONY_SHORE", 25);
        m.put("BIOME_SNOWY_BEACH", 26);
        m.put("BIOME_BIRCH_FOREST", 27);
        m.put("BIOME_DARK_FOREST", 29);
        m.put("BIOME_SNOWY_TAIGA", 30);
        m.put("BIOME_OLD_GROWTH_PINE_TAIGA", 32);
        m.put("BIOME_WINDSWEPT_FOREST", 34);
        m.put("BIOME_SAVANNA", 35);
        m.put("BIOME_SAVANNA_PLATEAU", 36);
        m.put("BIOME_BADLANDS", 37);
        m.put("BIOME_WOODED_BADLANDS", 38);
        m.put("BIOME_SMALL_END_ISLANDS", 40);
        m.put("BIOME_END_MIDLANDS", 41);
        m.put("BIOME_END_HIGHLANDS", 42);
        m.put("BIOME_END_BARRENS", 43);
        m.put("BIOME_WARM_OCEAN", 44);
        m.put("BIOME_LUKEWARM_OCEAN", 45);
        m.put("BIOME_COLD_OCEAN", 46);
        m.put("BIOME_DEEP_LUKEWARM_OCEAN", 48);
        m.put("BIOME_DEEP_COLD_OCEAN", 49);
        m.put("BIOME_DEEP_FROZEN_OCEAN", 50);
        m.put("BIOME_THE_VOID", 127);
        m.put("BIOME_SUNFLOWER_PLAINS", 129);
        m.put("BIOME_WINDSWEPT_GRAVELLY_HILLS", 131);
        m.put("BIOME_FLOWER_FOREST", 132);
        m.put("BIOME_ICE_SPIKES", 140);
        m.put("BIOME_OLD_GROWTH_BIRCH_FOREST", 155);
        m.put("BIOME_OLD_GROWTH_SPRUCE_TAIGA", 160);
        m.put("BIOME_WINDSWEPT_SAVANNA", 163);
        m.put("BIOME_ERODED_BADLANDS", 165);
        m.put("BIOME_BAMBOO_JUNGLE", 168);
        m.put("BIOME_SOUL_SAND_VALLEY", 170);
        m.put("BIOME_CRIMSON_FOREST", 171);
        m.put("BIOME_WARPED_FOREST", 172);
        m.put("BIOME_BASALT_DELTAS", 173);
        m.put("BIOME_DRIPSTONE_CAVES", 174);
        m.put("BIOME_LUSH_CAVES", 175);
        m.put("BIOME_MEADOW", 177);
        m.put("BIOME_GROVE", 178);
        m.put("BIOME_SNOWY_SLOPES", 179);
        m.put("BIOME_FROZEN_PEAKS", 180);
        m.put("BIOME_JAGGED_PEAKS", 181);
        m.put("BIOME_STONY_PEAKS", 182);
        m.put("BIOME_DEEP_DARK", 183);
        m.put("BIOME_MANGROVE_SWAMP", 184);
        m.put("BIOME_CHERRY_GROVE", 185);
        m.put("BIOME_PALE_GARDEN", 186);
        return m;
    }

    private static final class Parser {
        private final String s;
        private final int[] smoothCounter;
        private int pos;

        Parser(String s, int[] smoothCounter) {
            this.s = s;
            this.smoothCounter = smoothCounter;
        }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }

        private boolean peek(String tok) {
            skipWs();
            return s.startsWith(tok, pos);
        }

        private boolean match(String tok) {
            skipWs();
            if (s.startsWith(tok, pos)) {
                pos += tok.length();
                return true;
            }
            return false;
        }

        Expr parseTop() {
            return parseTernary();
        }

        private Expr parseTernary() {
            Expr cond = parseOr();
            if (match("?")) {
                Expr t = parseTernary();
                match(":");
                Expr f = parseTernary();
                return (ctx, out) -> {
                    Val cv = new Val();
                    cond.eval(ctx, cv);
                    if (cv.x() != 0.0f) t.eval(ctx, out);
                    else f.eval(ctx, out);
                };
            }
            return cond;
        }

        private Expr parseOr() {
            Expr left = parseAnd();
            while (match("||")) {
                Expr a = left;
                Expr b = parseAnd();
                left = (ctx, out) -> {
                    Val av = new Val();
                    a.eval(ctx, av);
                    if (av.x() != 0.0f) { out.setScalar(1.0f); return; }
                    b.eval(ctx, av);
                    out.setScalar(av.x() != 0.0f ? 1.0f : 0.0f);
                };
            }
            return left;
        }

        private Expr parseAnd() {
            Expr left = parseEq();
            while (match("&&")) {
                Expr a = left;
                Expr b = parseEq();
                left = (ctx, out) -> {
                    Val av = new Val();
                    a.eval(ctx, av);
                    if (av.x() == 0.0f) { out.setScalar(0.0f); return; }
                    b.eval(ctx, av);
                    out.setScalar(av.x() != 0.0f ? 1.0f : 0.0f);
                };
            }
            return left;
        }

        private Expr parseEq() {
            Expr left = parseRel();
            while (true) {
                if (match("==")) {
                    Expr a = left, b = parseRel();
                    left = (ctx, out) -> {
                        Val av = new Val(), bv = new Val();
                        a.eval(ctx, av); b.eval(ctx, bv);
                        out.setScalar(Math.abs(av.x() - bv.x()) < 1e-6f ? 1.0f : 0.0f);
                    };
                } else if (match("!=")) {
                    Expr a = left, b = parseRel();
                    left = (ctx, out) -> {
                        Val av = new Val(), bv = new Val();
                        a.eval(ctx, av); b.eval(ctx, bv);
                        out.setScalar(Math.abs(av.x() - bv.x()) >= 1e-6f ? 1.0f : 0.0f);
                    };
                } else break;
            }
            return left;
        }

        private Expr parseRel() {
            Expr left = parseAdd();
            while (true) {
                if (match("<=")) {
                    Expr a = left, b = parseAdd();
                    left = (ctx, out) -> { Val av = new Val(), bv = new Val(); a.eval(ctx, av); b.eval(ctx, bv); out.setScalar(av.x() <= bv.x() ? 1.0f : 0.0f); };
                } else if (match(">=")) {
                    Expr a = left, b = parseAdd();
                    left = (ctx, out) -> { Val av = new Val(), bv = new Val(); a.eval(ctx, av); b.eval(ctx, bv); out.setScalar(av.x() >= bv.x() ? 1.0f : 0.0f); };
                } else if (match("<")) {
                    Expr a = left, b = parseAdd();
                    left = (ctx, out) -> { Val av = new Val(), bv = new Val(); a.eval(ctx, av); b.eval(ctx, bv); out.setScalar(av.x() < bv.x() ? 1.0f : 0.0f); };
                } else if (match(">")) {
                    Expr a = left, b = parseAdd();
                    left = (ctx, out) -> { Val av = new Val(), bv = new Val(); a.eval(ctx, av); b.eval(ctx, bv); out.setScalar(av.x() > bv.x() ? 1.0f : 0.0f); };
                } else break;
            }
            return left;
        }

        private Expr parseAdd() {
            Expr left = parseMul();
            while (true) {
                if (match("+")) {
                    Expr a = left, b = parseMul();
                    left = binaryVecOp(a, b, '+');
                } else if (match("-")) {
                    Expr a = left, b = parseMul();
                    left = binaryVecOp(a, b, '-');
                } else break;
            }
            return left;
        }

        private Expr parseMul() {
            Expr left = parseUnary();
            while (true) {
                if (match("*")) {
                    Expr a = left, b = parseUnary();
                    left = binaryVecOp(a, b, '*');
                } else if (match("/")) {
                    Expr a = left, b = parseUnary();
                    left = binaryVecOp(a, b, '/');
                } else if (match("%")) {
                    Expr a = left, b = parseUnary();
                    left = binaryVecOp(a, b, '%');
                } else break;
            }
            return left;
        }

        private static Expr binaryVecOp(Expr a, Expr b, char op) {
            return (ctx, out) -> {
                Val av = new Val(), bv = new Val();
                a.eval(ctx, av);
                b.eval(ctx, bv);
                int d = Math.max(av.dim, bv.dim);
                out.dim = d;
                for (int i = 0; i < d; i++) {
                    float x = av.dim == 1 ? av.v[0] : av.v[i];
                    float y = bv.dim == 1 ? bv.v[0] : bv.v[i];
                    out.v[i] = switch (op) {
                        case '+' -> x + y;
                        case '-' -> x - y;
                        case '*' -> x * y;
                        case '/' -> Math.abs(y) > 1e-12f ? x / y : 0.0f;
                        case '%' -> Math.abs(y) > 1e-12f ? (float) (x - y * Math.floor(x / y)) : 0.0f;
                        default -> 0.0f;
                    };
                }
            };
        }

        private Expr parseUnary() {
            skipWs();
            if (match("!")) {
                Expr inner = parseUnary();
                return (ctx, out) -> { inner.eval(ctx, out); out.setScalar(out.x() == 0.0f ? 1.0f : 0.0f); };
            }
            if (match("-")) {
                Expr inner = parseUnary();
                return (ctx, out) -> {
                    inner.eval(ctx, out);
                    for (int i = 0; i < out.dim; i++) out.v[i] = -out.v[i];
                };
            }
            if (match("+")) {
                return parseUnary();
            }
            return parsePostfix();
        }

        private Expr parsePostfix() {
            Expr base = parsePrimary();
            while (match(".")) {
                skipWs();
                int start = pos;
                while (pos < s.length() && (Character.isLetterOrDigit(s.charAt(pos)) || s.charAt(pos) == '_')) pos++;
                String field = s.substring(start, pos);
                int cIdx = swizzleIndex(field);
                if (cIdx >= 0) {
                    Expr prev = base;
                    base = (ctx, out) -> {
                        prev.eval(ctx, out);
                        out.setScalar(out.v[Math.min(3, cIdx)]);
                    };
                }
            }
            return base;
        }

        private static int swizzleIndex(String f) {
            return switch (f) {
                case "x", "r", "s", "0" -> 0;
                case "y", "g", "t", "1" -> 1;
                case "z", "b", "p", "2" -> 2;
                case "w", "a", "q", "3" -> 3;
                default -> -1;
            };
        }

        private Expr parsePrimary() {
            skipWs();
            if (match("(")) {
                Expr inner = parseTop();
                match(")");
                return inner;
            }
            if (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) {
                int start = pos;
                while (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) pos++;
                if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                    pos++;
                    if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                    while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
                }
                if (pos < s.length() && (s.charAt(pos) == 'f' || s.charAt(pos) == 'F')) pos++;
                String tok = s.substring(start, pos).replace("f", "").replace("F", "");
                float val;
                try { val = (float) Double.parseDouble(tok); } catch (NumberFormatException e) { val = 0.0f; }
                float fv = val;
                return (ctx, out) -> out.setScalar(fv);
            }
            if (pos < s.length() && (Character.isLetter(s.charAt(pos)) || s.charAt(pos) == '_')) {
                int start = pos;
                while (pos < s.length() && (Character.isLetterOrDigit(s.charAt(pos)) || s.charAt(pos) == '_')) pos++;
                String id = s.substring(start, pos);

                // Check OptiFine matrix element syntax: `matName.col.row`
                if (isMatrixName(id) && peek(".")) {
                    match(".");
                    int col = parseSmallInt();
                    match(".");
                    int row = parseSmallInt();
                    return matrixElementExpr(id, col, row);
                }

                // Function call
                if (match("(")) {
                    List<Expr> args = new ArrayList<>();
                    if (!peek(")")) {
                        do {
                            args.add(parseTop());
                        } while (match(","));
                    }
                    match(")");
                    return buildFunctionExpr(id, args);
                }

                // Constants & variable lookup
                if ("true".equalsIgnoreCase(id)) return (ctx, out) -> out.setScalar(1.0f);
                if ("false".equalsIgnoreCase(id)) return (ctx, out) -> out.setScalar(0.0f);
                if ("pi".equalsIgnoreCase(id)) return (ctx, out) -> out.setScalar((float) Math.PI);
                Integer biomeConst = BIOME_IDS.get(id);
                if (biomeConst != null) {
                    float bv = biomeConst;
                    return (ctx, out) -> out.setScalar(bv);
                }
                return variableExpr(id);
            }
            return (ctx, out) -> out.setScalar(0.0f);
        }

        private int parseSmallInt() {
            skipWs();
            int start = pos;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            if (pos == start) return 0;
            try { return Integer.parseInt(s.substring(start, pos)); } catch (NumberFormatException e) { return 0; }
        }

        private static boolean isMatrixName(String id) {
            return switch (id) {
                case "gbufferModelView", "gbufferModelViewInverse", "gbufferPreviousModelView",
                     "gbufferProjection", "gbufferProjectionInverse", "gbufferPreviousProjection",
                     "shadowModelView", "shadowModelViewInverse",
                     "shadowProjection", "shadowProjectionInverse" -> true;
                default -> false;
            };
        }

        private static Expr matrixElementExpr(String matName, int col, int row) {
            int c = Math.clamp(col, 0, 3);
            int r = Math.clamp(row, 0, 3);
            return (ctx, out) -> {
                FrameUniforms u = ctx.u;
                Matrix4f m = switch (matName) {
                    case "gbufferModelView" -> u.modelView;
                    case "gbufferModelViewInverse" -> u.modelViewInverse;
                    case "gbufferPreviousModelView" -> u.previousModelView;
                    case "gbufferProjection" -> u.projection;
                    case "gbufferProjectionInverse" -> u.projectionInverse;
                    case "gbufferPreviousProjection" -> u.previousProjection;
                    case "shadowModelView" -> u.shadowModelView;
                    case "shadowModelViewInverse" -> u.shadowModelViewInverse;
                    case "shadowProjection" -> u.shadowProjection;
                    case "shadowProjectionInverse" -> u.shadowProjectionInverse;
                    default -> null;
                };
                out.setScalar(m != null ? m.get(c, r) : 0.0f);
            };
        }

        private static Expr variableExpr(String name) {
            return (ctx, out) -> {
                float[] local = ctx.locals.get(name);
                if (local != null) {
                    out.setVec(
                        local.length,
                        local.length > 0 ? local[0] : 0f,
                        local.length > 1 ? local[1] : 0f,
                        local.length > 2 ? local[2] : 0f,
                        local.length > 3 ? local[3] : 0f
                    );
                    return;
                }
                FrameUniforms u = ctx.u;
                switch (name) {
                    case "sunAngle" -> out.setScalar(u.sunAngle);
                    case "shadowAngle" -> out.setScalar(u.shadowAngle);
                    case "worldTime", "day_time", "world_time" -> out.setScalar(u.worldTime);
                    case "worldDay", "day_count" -> out.setScalar(u.worldDay);
                    case "moonPhase" -> out.setScalar(u.moonPhase);
                    case "rainStrength" -> out.setScalar(u.rainStrength);
                    case "wetness" -> out.setScalar(u.wetness);
                    case "thunderStrength" -> out.setScalar(u.thunderStrength);
                    case "frameTime" -> out.setScalar(u.frameTime);
                    case "frameTimeCounter" -> out.setScalar(u.frameTimeCounter);
                    case "frameCounter" -> out.setScalar(u.frameCounter);
                    case "viewWidth" -> out.setScalar(u.viewWidth);
                    case "viewHeight" -> out.setScalar(u.viewHeight);
                    case "aspectRatio" -> out.setScalar(u.aspectRatio);
                    case "near" -> out.setScalar(u.near);
                    case "far", "farPlane" -> out.setScalar(u.far);
                    case "eyeAltitude" -> out.setScalar(u.eyeAltitude);
                    case "isEyeInWater" -> out.setScalar(u.isEyeInWater);
                    case "nightVision" -> out.setScalar(u.nightVision);
                    case "blindness" -> out.setScalar(u.blindness);
                    case "darknessFactor" -> out.setScalar(u.darknessFactor);
                    case "darknessLightFactor" -> out.setScalar(u.darknessLightFactor);
                    case "screenBrightness" -> out.setScalar(u.screenBrightness);
                    case "hideGUI" -> out.setScalar(u.hideGUI);
                    case "firstPersonCamera" -> out.setScalar(u.firstPersonCamera);
                    case "cloudHeight" -> out.setScalar(Float.isFinite(u.cloudHeight) ? u.cloudHeight : 192.0f);
                    case "centerDepthSmooth" -> out.setScalar(u.centerDepthSmooth);
                    case "heldItemId" -> out.setScalar(u.heldItemId);
                    case "heldItemId2" -> out.setScalar(u.heldItemId2);
                    case "heldBlockLightValue" -> out.setScalar(u.heldBlockLightValue);
                    case "heldBlockLightValue2" -> out.setScalar(u.heldBlockLightValue2);
                    case "biome" -> out.setScalar(u.biomeId);
                    case "biome_category" -> out.setScalar(u.biomeCategory);
                    case "biome_precipitation" -> out.setScalar(u.biomePrecipitation);
                    case "temperature" -> out.setScalar(u.biomeTemperature);
                    case "rainfall" -> out.setScalar(u.biomeRainfall);
                    case "is_alive" -> out.setScalar(u.playerHealth > 0.0f ? 1.0f : 0.0f);
                    case "is_in_water" -> out.setScalar(u.isEyeInWater == 1 ? 1.0f : 0.0f);
                    case "is_in_lava" -> out.setScalar(u.isEyeInWater == 2 ? 1.0f : 0.0f);
                    case "is_wet" -> out.setScalar(u.rainStrength > 0.01f || u.isEyeInWater == 1 ? 1.0f : 0.0f);
                    case "is_day" -> out.setScalar(u.sunAngle < 0.5f ? 1.0f : 0.0f);
                    case "is_night" -> out.setScalar(u.sunAngle >= 0.5f ? 1.0f : 0.0f);
                    case "currentPlayerHealth" -> out.setScalar(u.playerMaxHealth > 0.0f ? (u.playerHealth / u.playerMaxHealth) : 1.0f);
                    case "maxPlayerHealth", "maxHealth" -> out.setScalar(u.playerMaxHealth > 0.0f ? u.playerMaxHealth : 20.0f);
                    case "health" -> out.setScalar(u.playerHealth);
                    case "is_hurt" -> out.setScalar(u.playerHurt ? 1.0f : 0.0f);
                    case "playerMood" -> out.setScalar(0.0f);
                    case "cameraPosition", "eyePosition" -> out.setVec(3, u.cameraPosition.x, u.cameraPosition.y, u.cameraPosition.z, 0f);
                    case "previousCameraPosition" -> out.setVec(3, u.previousCameraPosition.x, u.previousCameraPosition.y, u.previousCameraPosition.z, 0f);
                    case "sunPosition" -> out.setVec(3, u.sunPosition.x, u.sunPosition.y, u.sunPosition.z, 0f);
                    case "moonPosition" -> out.setVec(3, u.moonPosition.x, u.moonPosition.y, u.moonPosition.z, 0f);
                    case "shadowLightPosition" -> out.setVec(3, u.shadowLightPosition.x, u.shadowLightPosition.y, u.shadowLightPosition.z, 0f);
                    case "upPosition" -> out.setVec(3, u.upPosition.x, u.upPosition.y, u.upPosition.z, 0f);
                    case "skyColor" -> out.setVec(3, u.skyColor.x, u.skyColor.y, u.skyColor.z, 0f);
                    case "fogColor" -> out.setVec(3, u.fogColor.x, u.fogColor.y, u.fogColor.z, 0f);
                    case "playerLookVector" -> out.setVec(3, u.playerLookVector.x, u.playerLookVector.y, u.playerLookVector.z, 0f);
                    case "eyeBrightness" -> out.setVec(2, u.eyeBrightnessX, u.eyeBrightnessY, 0f, 0f);
                    case "eyeBrightnessSmooth" -> out.setVec(2, u.eyeBrightnessSmoothX, u.eyeBrightnessSmoothY, 0f, 0f);
                    case "lightningBoltPosition" -> out.setVec(4, 0f, 0f, 0f, 0f);
                    default -> out.setScalar(0.0f);
                }
            };
        }

        private Expr buildFunctionExpr(String fn, List<Expr> args) {
            return switch (fn) {
                case "if" -> (ctx, out) -> {
                    int n = args.size();
                    Val tmp = new Val();
                    for (int i = 0; i + 1 < n; i += 2) {
                        args.get(i).eval(ctx, tmp);
                        if (tmp.x() != 0.0f) {
                            args.get(i + 1).eval(ctx, out);
                            return;
                        }
                    }
                    if (n % 2 == 1) {
                        args.get(n - 1).eval(ctx, out);
                    } else {
                        out.setScalar(0.0f);
                    }
                };
                case "smooth" -> {
                    int siteId = smoothCounter[0]++;
                    yield (ctx, out) -> {
                        Val t0 = new Val(), t1 = new Val(), t2 = new Val(), t3 = new Val();
                        if (args.size() == 2) {
                            args.get(0).eval(ctx, t0);
                            args.get(1).eval(ctx, t1);
                            out.setScalar(ctx.evalSmooth(siteId, -1, t0.x(), t1.x(), t1.x()));
                        } else if (args.size() == 3) {
                            args.get(0).eval(ctx, t0);
                            args.get(1).eval(ctx, t1);
                            args.get(2).eval(ctx, t2);
                            out.setScalar(ctx.evalSmooth(siteId, -1, t0.x(), t1.x(), t2.x()));
                        } else if (args.size() >= 4) {
                            // OptiFine 4-arg smooth(id, val, fadeUp, fadeDown)
                            args.get(0).eval(ctx, t0);
                            args.get(1).eval(ctx, t1);
                            args.get(2).eval(ctx, t2);
                            args.get(3).eval(ctx, t3);
                            // Combine call-site + explicit id so two different uniforms reusing id=2 (e.g. Solas)
                            // never overwrite each other's smoother state!
                            int key = siteId * 1000 + Math.round(t0.x());
                            out.setScalar(ctx.evalSmooth(siteId, key, t1.x(), t2.x(), t3.x()));
                        } else if (args.size() == 1) {
                            args.get(0).eval(ctx, out);
                        } else {
                            out.setScalar(0.0f);
                        }
                    };
                }
                case "in" -> (ctx, out) -> {
                    if (args.size() < 2) { out.setScalar(0.0f); return; }
                    Val lhs = new Val(), rhs = new Val();
                    args.get(0).eval(ctx, lhs);
                    for (int i = 1; i < args.size(); i++) {
                        args.get(i).eval(ctx, rhs);
                        if (Math.abs(lhs.x() - rhs.x()) < 1e-4f) {
                            out.setScalar(1.0f);
                            return;
                        }
                    }
                    out.setScalar(0.0f);
                };
                case "between" -> (ctx, out) -> {
                    if (args.size() < 3) { out.setScalar(0.0f); return; }
                    Val v = new Val(), lo = new Val(), hi = new Val();
                    args.get(0).eval(ctx, v); args.get(1).eval(ctx, lo); args.get(2).eval(ctx, hi);
                    out.setScalar(v.x() >= lo.x() && v.x() <= hi.x() ? 1.0f : 0.0f);
                };
                case "equals" -> (ctx, out) -> {
                    if (args.size() < 3) { out.setScalar(0.0f); return; }
                    Val a = new Val(), b = new Val(), eps = new Val();
                    args.get(0).eval(ctx, a); args.get(1).eval(ctx, b); args.get(2).eval(ctx, eps);
                    out.setScalar(Math.abs(a.x() - b.x()) <= Math.abs(eps.x()) ? 1.0f : 0.0f);
                };
                case "clamp" -> (ctx, out) -> {
                    if (args.size() < 3) { out.setScalar(0.0f); return; }
                    Val v = new Val(), lo = new Val(), hi = new Val();
                    args.get(0).eval(ctx, v); args.get(1).eval(ctx, lo); args.get(2).eval(ctx, hi);
                    out.setScalar(Math.max(lo.x(), Math.min(hi.x(), v.x())));
                };
                case "min" -> (ctx, out) -> {
                    if (args.isEmpty()) { out.setScalar(0.0f); return; }
                    Val t = new Val();
                    args.get(0).eval(ctx, t);
                    float best = t.x();
                    for (int i = 1; i < args.size(); i++) {
                        args.get(i).eval(ctx, t);
                        if (t.x() < best) best = t.x();
                    }
                    out.setScalar(best);
                };
                case "max" -> (ctx, out) -> {
                    if (args.isEmpty()) { out.setScalar(0.0f); return; }
                    Val t = new Val();
                    args.get(0).eval(ctx, t);
                    float best = t.x();
                    for (int i = 1; i < args.size(); i++) {
                        args.get(i).eval(ctx, t);
                        if (t.x() > best) best = t.x();
                    }
                    out.setScalar(best);
                };
                case "mix", "lerp" -> (ctx, out) -> {
                    if (args.size() < 3) { out.setScalar(0.0f); return; }
                    Val a = new Val(), b = new Val(), t = new Val();
                    args.get(0).eval(ctx, a); args.get(1).eval(ctx, b); args.get(2).eval(ctx, t);
                    int d = Math.max(a.dim, b.dim);
                    out.dim = d;
                    for (int i = 0; i < d; i++) {
                        float ax = a.dim == 1 ? a.v[0] : a.v[i];
                        float bx = b.dim == 1 ? b.v[0] : b.v[i];
                        float tx = t.dim == 1 ? t.v[0] : t.v[i];
                        out.v[i] = ax + (bx - ax) * tx;
                    }
                };
                case "smoothstep" -> (ctx, out) -> {
                    if (args.size() < 3) { out.setScalar(0.0f); return; }
                    Val e0 = new Val(), e1 = new Val(), x = new Val();
                    args.get(0).eval(ctx, e0); args.get(1).eval(ctx, e1); args.get(2).eval(ctx, x);
                    float denom = e1.x() - e0.x();
                    float t = Math.abs(denom) > 1e-9f ? Math.clamp((x.x() - e0.x()) / denom, 0.0f, 1.0f) : 0.0f;
                    out.setScalar(t * t * (3.0f - 2.0f * t));
                };
                case "step" -> (ctx, out) -> {
                    if (args.size() < 2) { out.setScalar(0.0f); return; }
                    Val e = new Val(), x = new Val();
                    args.get(0).eval(ctx, e); args.get(1).eval(ctx, x);
                    out.setScalar(x.x() < e.x() ? 0.0f : 1.0f);
                };
                case "frac", "fract" -> unaryMath(args, x -> x - Math.floor(x));
                case "floor" -> unaryMath(args, Math::floor);
                case "ceil" -> unaryMath(args, Math::ceil);
                case "round" -> unaryMath(args, x -> (double) Math.round(x));
                case "trunc" -> unaryMath(args, x -> x >= 0.0 ? Math.floor(x) : Math.ceil(x));
                case "abs" -> unaryMath(args, Math::abs);
                case "sign" -> unaryMath(args, Math::signum);
                case "sqrt" -> unaryMath(args, x -> x > 0.0 ? Math.sqrt(x) : 0.0);
                case "sin" -> unaryMath(args, Math::sin);
                case "cos" -> unaryMath(args, Math::cos);
                case "tan" -> unaryMath(args, Math::tan);
                case "asin" -> unaryMath(args, x -> Math.asin(Math.clamp(x, -1.0, 1.0)));
                case "acos" -> unaryMath(args, x -> Math.acos(Math.clamp(x, -1.0, 1.0)));
                case "atan" -> args.size() >= 2
                    ? binaryMath(args, Math::atan2)
                    : unaryMath(args, Math::atan);
                case "atan2" -> binaryMath(args, Math::atan2);
                case "torad" -> unaryMath(args, Math::toRadians);
                case "todeg" -> unaryMath(args, Math::toDegrees);
                case "exp" -> unaryMath(args, Math::exp);
                case "exp2" -> unaryMath(args, x -> Math.pow(2.0, x));
                case "log" -> unaryMath(args, x -> x > 0.0 ? Math.log(x) : 0.0);
                case "log2" -> unaryMath(args, x -> x > 0.0 ? Math.log(x) / Math.log(2.0) : 0.0);
                case "log10" -> unaryMath(args, x -> x > 0.0 ? Math.log10(x) : 0.0);
                case "pow" -> binaryMath(args, Math::pow);
                case "mod", "fmod" -> binaryMath(args, (x, y) -> Math.abs(y) > 1e-12 ? x - y * Math.floor(x / y) : 0.0);
                case "vec2", "ivec2" -> buildVecCtor(2, args);
                case "vec3", "ivec3" -> buildVecCtor(3, args);
                case "vec4", "ivec4" -> buildVecCtor(4, args);
                case "dot" -> (ctx, out) -> {
                    if (args.size() < 2) { out.setScalar(0.0f); return; }
                    Val a = new Val(), b = new Val();
                    args.get(0).eval(ctx, a); args.get(1).eval(ctx, b);
                    int d = Math.max(a.dim, b.dim);
                    float sum = 0.0f;
                    for (int i = 0; i < d; i++) sum += a.v[i] * b.v[i];
                    out.setScalar(sum);
                };
                case "length" -> (ctx, out) -> {
                    if (args.isEmpty()) { out.setScalar(0.0f); return; }
                    Val a = new Val();
                    args.get(0).eval(ctx, a);
                    float sum = 0.0f;
                    for (int i = 0; i < a.dim; i++) sum += a.v[i] * a.v[i];
                    out.setScalar((float) Math.sqrt(sum));
                };
                case "normalize" -> (ctx, out) -> {
                    if (args.isEmpty()) { out.setScalar(0.0f); return; }
                    args.get(0).eval(ctx, out);
                    float sum = 0.0f;
                    for (int i = 0; i < out.dim; i++) sum += out.v[i] * out.v[i];
                    float inv = sum > 1e-12f ? (float) (1.0 / Math.sqrt(sum)) : 0.0f;
                    for (int i = 0; i < out.dim; i++) out.v[i] *= inv;
                };
                case "float", "int", "bool" -> (ctx, out) -> {
                    if (!args.isEmpty()) {
                        args.get(0).eval(ctx, out);
                        out.setScalar(out.x());
                    } else {
                        out.setScalar(0.0f);
                    }
                };
                default -> (ctx, out) -> {
                    if (!args.isEmpty()) args.get(0).eval(ctx, out);
                    else out.setScalar(0.0f);
                };
            };
        }

        private static Expr buildVecCtor(int targetDim, List<Expr> args) {
            return (ctx, out) -> {
                out.dim = targetDim;
                if (args.size() == 1) {
                    Val single = new Val();
                    args.get(0).eval(ctx, single);
                    if (single.dim == 1) {
                        for (int i = 0; i < targetDim; i++) out.v[i] = single.v[0];
                    } else {
                        for (int i = 0; i < targetDim; i++) out.v[i] = i < single.dim ? single.v[i] : 0.0f;
                    }
                    return;
                }
                int cursor = 0;
                Val tmp = new Val();
                for (Expr arg : args) {
                    if (cursor >= targetDim) break;
                    arg.eval(ctx, tmp);
                    for (int k = 0; k < tmp.dim && cursor < targetDim; k++) {
                        out.v[cursor++] = tmp.v[k];
                    }
                }
                while (cursor < targetDim) out.v[cursor++] = 0.0f;
            };
        }

        @FunctionalInterface
        private interface DoubleUnary { double apply(double x); }

        @FunctionalInterface
        private interface DoubleBinary { double apply(double x, double y); }

        private static Expr unaryMath(List<Expr> args, DoubleUnary fn) {
            return (ctx, out) -> {
                if (args.isEmpty()) { out.setScalar(0.0f); return; }
                args.get(0).eval(ctx, out);
                for (int i = 0; i < out.dim; i++) out.v[i] = (float) fn.apply(out.v[i]);
            };
        }

        private static Expr binaryMath(List<Expr> args, DoubleBinary fn) {
            return (ctx, out) -> {
                if (args.size() < 2) { out.setScalar(0.0f); return; }
                Val a = new Val(), b = new Val();
                args.get(0).eval(ctx, a);
                args.get(1).eval(ctx, b);
                out.setScalar((float) fn.apply(a.x(), b.x()));
            };
        }
    }
}
