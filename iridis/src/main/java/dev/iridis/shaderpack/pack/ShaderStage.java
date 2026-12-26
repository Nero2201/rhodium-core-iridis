package dev.iridis.shaderpack.pack;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Canonical Iris/OptiFine shaderpack program stage identifiers and fallback inheritance rules.
 */
public final class ShaderStage {
    public enum Phase {
        SETUP,
        BEGIN,
        SHADOW,
        SHADOW_COMPUTE,
        PREPARE,
        GBUFFERS,
        DEFERRED,
        COMPOSITE,
        FINAL
    }

    private static final Pattern INDEXED_PASS = Pattern.compile("^(setup|begin|shadowcomp|prepare|deferred|composite)(\\d*)(?:_([a-z]))?$");

    public static final String SHADOW = "shadow";
    public static final String SHADOW_SOLID = "shadow_solid";
    public static final String SHADOW_CUTOUT = "shadow_cutout";
    public static final String SHADOW_ENTITIES = "shadow_entities";
    public static final String GBUFFERS_BASIC = "gbuffers_basic";
    public static final String GBUFFERS_LINE = "gbuffers_line";
    public static final String GBUFFERS_TEXTURED = "gbuffers_textured";
    public static final String GBUFFERS_TEXTURED_LIT = "gbuffers_textured_lit";
    public static final String GBUFFERS_SKYBASIC = "gbuffers_skybasic";
    public static final String GBUFFERS_SKYTEXTURED = "gbuffers_skytextured";
    public static final String GBUFFERS_CLOUDS = "gbuffers_clouds";
    public static final String GBUFFERS_TERRAIN = "gbuffers_terrain";
    public static final String GBUFFERS_TERRAIN_SOLID = "gbuffers_terrain_solid";
    public static final String GBUFFERS_TERRAIN_CUTOUT = "gbuffers_terrain_cutout";
    public static final String GBUFFERS_DAMAGEDBLOCK = "gbuffers_damagedblock";
    public static final String GBUFFERS_BLOCK = "gbuffers_block";
    public static final String GBUFFERS_BLOCK_TRANSLUCENT = "gbuffers_block_translucent";
    public static final String GBUFFERS_BEACONBEAM = "gbuffers_beaconbeam";
    public static final String GBUFFERS_ITEM = "gbuffers_item";
    public static final String GBUFFERS_ENTITIES = "gbuffers_entities";
    public static final String GBUFFERS_ENTITIES_TRANSLUCENT = "gbuffers_entities_translucent";
    public static final String GBUFFERS_ENTITIES_GLOWING = "gbuffers_entities_glowing";
    public static final String GBUFFERS_LIGHTNING = "gbuffers_lightning";
    public static final String GBUFFERS_ARMOR_GLINT = "gbuffers_armor_glint";
    public static final String GBUFFERS_SPIDEREYES = "gbuffers_spidereyes";
    public static final String GBUFFERS_HAND = "gbuffers_hand";
    public static final String GBUFFERS_WEATHER = "gbuffers_weather";
    public static final String GBUFFERS_WATER = "gbuffers_water";
    public static final String GBUFFERS_HAND_WATER = "gbuffers_hand_water";
    public static final String FINAL = "final";

    private ShaderStage() {}

    public static String baseProgramName(String programName) {
        if (programName == null) return "";
        return programName.endsWith(".csh") ? programName.substring(0, programName.length() - 4) : programName;
    }

    public static Phase phaseOf(String programName) {
        String base = baseProgramName(programName);
        if (base.isEmpty()) return Phase.GBUFFERS;
        if (base.equals(FINAL)) return Phase.FINAL;
        if (base.startsWith("setup")) return Phase.SETUP;
        if (base.startsWith("begin")) return Phase.BEGIN;
        if (base.startsWith("shadowcomp")) return Phase.SHADOW_COMPUTE;
        if (base.startsWith("shadow")) return Phase.SHADOW;
        if (base.startsWith("prepare")) return Phase.PREPARE;
        if (base.startsWith("deferred")) return Phase.DEFERRED;
        if (base.startsWith("composite")) return Phase.COMPOSITE;
        return Phase.GBUFFERS;
    }

    public static boolean isFullscreenPass(String programName) {
        Phase p = phaseOf(programName);
        return p == Phase.PREPARE || p == Phase.DEFERRED || p == Phase.COMPOSITE || p == Phase.FINAL;
    }

    /** Returns true for stages rendered directly from MC 26.4's GPU indirect TerrainVertexBuffer. */
    public static boolean isTerrainIndirectProgram(String programName) {
        if (programName == null) return false;
        return programName.equals(SHADOW)
            || programName.equals(SHADOW_SOLID)
            || programName.equals(SHADOW_CUTOUT)
            || programName.equals(GBUFFERS_TERRAIN)
            || programName.equals(GBUFFERS_TERRAIN_SOLID)
            || programName.equals(GBUFFERS_TERRAIN_CUTOUT)
            || programName.equals(GBUFFERS_WATER);
    }

    public static int passIndex(String programName) {
        String base = baseProgramName(programName);
        Matcher m = INDEXED_PASS.matcher(base);
        if (!m.matches()) return -1;
        String num = m.group(2);
        int major = num.isEmpty() ? 0 : Integer.parseInt(num);
        String sub = m.group(3);
        int minor = (sub != null && !sub.isEmpty()) ? (sub.charAt(0) - 'a' + 1) : 0;
        return major * 32 + minor;
    }

    public static boolean isKnownProgramName(String programName) {
        String base = baseProgramName(programName);
        if (base.isEmpty()) return false;
        if (base.equals(FINAL) || base.equals(SHADOW)
            || base.equals(SHADOW_SOLID) || base.equals(SHADOW_CUTOUT)
            || base.equals(SHADOW_ENTITIES) || base.startsWith("gbuffers_")) {
            return true;
        }
        return INDEXED_PASS.matcher(base).matches();
    }

    /**
     * Returns the OptiFine/Iris fallback resolution chain for a given gbuffer or shadow program.
     */
    public static List<String> fallbackChain(String programName) {
        return switch (programName) {
            case GBUFFERS_TERRAIN_SOLID, GBUFFERS_TERRAIN_CUTOUT ->
                List.of(programName, GBUFFERS_TERRAIN, GBUFFERS_TEXTURED_LIT, GBUFFERS_TEXTURED, GBUFFERS_BASIC);
            case GBUFFERS_TERRAIN, GBUFFERS_DAMAGEDBLOCK, GBUFFERS_BLOCK, GBUFFERS_ENTITIES, GBUFFERS_HAND, GBUFFERS_ITEM ->
                List.of(programName, GBUFFERS_TEXTURED_LIT, GBUFFERS_TEXTURED, GBUFFERS_BASIC);
            case GBUFFERS_ENTITIES_TRANSLUCENT, GBUFFERS_ENTITIES_GLOWING ->
                List.of(programName, GBUFFERS_ENTITIES, GBUFFERS_TEXTURED_LIT, GBUFFERS_TEXTURED, GBUFFERS_BASIC);
            case GBUFFERS_BLOCK_TRANSLUCENT ->
                List.of(GBUFFERS_BLOCK_TRANSLUCENT, GBUFFERS_BLOCK, GBUFFERS_TERRAIN, GBUFFERS_TEXTURED_LIT, GBUFFERS_TEXTURED, GBUFFERS_BASIC);
            case GBUFFERS_LIGHTNING ->
                List.of(GBUFFERS_LIGHTNING, GBUFFERS_ENTITIES, GBUFFERS_BASIC);
            case GBUFFERS_WATER ->
                List.of(GBUFFERS_WATER, GBUFFERS_TERRAIN, GBUFFERS_TEXTURED_LIT, GBUFFERS_TEXTURED, GBUFFERS_BASIC);
            case GBUFFERS_HAND_WATER ->
                List.of(GBUFFERS_HAND_WATER, GBUFFERS_HAND, GBUFFERS_WATER, GBUFFERS_TEXTURED_LIT, GBUFFERS_TEXTURED, GBUFFERS_BASIC);
            case GBUFFERS_CLOUDS, GBUFFERS_SKYTEXTURED, GBUFFERS_BEACONBEAM, GBUFFERS_WEATHER, GBUFFERS_ARMOR_GLINT, GBUFFERS_SPIDEREYES ->
                List.of(programName, GBUFFERS_TEXTURED, GBUFFERS_BASIC);
            case GBUFFERS_SKYBASIC, GBUFFERS_LINE ->
                List.of(programName, GBUFFERS_BASIC);
            case GBUFFERS_TEXTURED_LIT ->
                List.of(GBUFFERS_TEXTURED_LIT, GBUFFERS_TEXTURED, GBUFFERS_BASIC);
            case GBUFFERS_TEXTURED ->
                List.of(GBUFFERS_TEXTURED, GBUFFERS_BASIC);
            case SHADOW_SOLID, SHADOW_CUTOUT, SHADOW_ENTITIES ->
                List.of(programName, SHADOW);
            default -> List.of(programName);
        };
    }
}
