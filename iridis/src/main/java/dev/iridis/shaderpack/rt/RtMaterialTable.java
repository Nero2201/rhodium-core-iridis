package dev.iridis.shaderpack.rt;

/**
 * Semantic Minecraft RTX material IDs and emitter palette for Iridis RT (Native Metal 4.0
 * Hardware Ray Tracing).
 *
 * <p>Every block ID written here is embedded in {@code BuiltInShaderPacks.createRtPack()}'s
 * {@code block.properties}, so {@code BlockIdContext} + {@code SectionBufferBuilderMixin}
 * automatically tag every Minecraft 26.4 chunk quad with its material ID and light emission
 * at zero extra runtime cost.
 */
public final class RtMaterialTable {
    // ---- Dielectric / Transparent / Architectural Surfaces (1..99) ----
    public static final int MAT_DEFAULT = 0;
    public static final int MAT_WATER = 1;
    public static final int MAT_ICE = 2;
    public static final int MAT_GLASS_CLEAR = 3;
    public static final int MAT_GLASS_STAINED = 4;
    public static final int MAT_POLISHED = 5;
    public static final int MAT_FOLIAGE = 6;
    public static final int MAT_BRIGHT_DIFFUSE = 7;
    public static final int MAT_SLIME_HONEY = 8;

    // ---- Metals & Gems (100..119) ----
    public static final int MAT_GOLD = 100;
    public static final int MAT_IRON = 101;
    public static final int MAT_COPPER = 102;
    public static final int MAT_DIAMOND = 103;
    public static final int MAT_EMERALD = 104;
    public static final int MAT_AMETHYST = 105;
    public static final int MAT_NETHERITE = 106;
    public static final int MAT_OBSIDIAN = 107;
    public static final int MAT_LAPIS_QUARTZ = 108;

    // ---- Colored Emissive Area Lights (200..225) ----
    public static final int MAT_EMIT_TORCH = 200;
    public static final int MAT_EMIT_LANTERN = 201;
    public static final int MAT_EMIT_SOUL = 202;
    public static final int MAT_EMIT_SEA_LANTERN = 203;
    public static final int MAT_EMIT_GLOWSTONE = 204;
    public static final int MAT_EMIT_LAVA = 205;
    public static final int MAT_EMIT_REDSTONE = 206;
    public static final int MAT_EMIT_REDSTONE_LAMP = 207;
    public static final int MAT_EMIT_FROGLIGHT_OCHRE = 208;
    public static final int MAT_EMIT_FROGLIGHT_VERDANT = 209;
    public static final int MAT_EMIT_FROGLIGHT_PEARLESCENT = 210;
    public static final int MAT_EMIT_BEACON_ENDROD = 211;
    public static final int MAT_EMIT_PURPLE = 212;
    public static final int MAT_EMIT_COPPER_BULB = 213;
    public static final int MAT_EMIT_FIRE = 214;
    public static final int MAT_EMIT_PORTAL = 215;

    private RtMaterialTable() {}

    public static boolean isEmitterId(int blockId) {
        return blockId >= 200 && blockId <= 225;
    }

    /**
     * Resolves linear RGB color and radiometric intensity [r, g, b, intensity] for a glowing block
     * (used by {@link RtWorldSceneManager} to build the GPU emissive area-light buffer for NEE/RIS).
     */
    public static void resolveEmitterColor(int blockId, int emissionLevel, float[] outRgbi) {
        float scale = emissionLevel > 0 ? Math.max(0.35f, emissionLevel / 15.0f) : 0.85f;
        switch (blockId) {
            case MAT_EMIT_TORCH -> {
                outRgbi[0] = 1.00f; outRgbi[1] = 0.54f; outRgbi[2] = 0.16f; outRgbi[3] = 5.8f * scale;
            }
            case MAT_EMIT_LANTERN -> {
                outRgbi[0] = 1.00f; outRgbi[1] = 0.66f; outRgbi[2] = 0.24f; outRgbi[3] = 6.8f * scale;
            }
            case MAT_EMIT_SOUL -> {
                outRgbi[0] = 0.14f; outRgbi[1] = 0.88f; outRgbi[2] = 1.00f; outRgbi[3] = 6.5f * scale;
            }
            case MAT_EMIT_SEA_LANTERN -> {
                outRgbi[0] = 0.36f; outRgbi[1] = 0.94f; outRgbi[2] = 1.00f; outRgbi[3] = 8.0f * scale;
            }
            case MAT_EMIT_GLOWSTONE -> {
                outRgbi[0] = 1.00f; outRgbi[1] = 0.72f; outRgbi[2] = 0.24f; outRgbi[3] = 7.6f * scale;
            }
            case MAT_EMIT_LAVA -> {
                outRgbi[0] = 1.00f; outRgbi[1] = 0.26f; outRgbi[2] = 0.03f; outRgbi[3] = 8.5f * scale;
            }
            case MAT_EMIT_REDSTONE -> {
                outRgbi[0] = 1.00f; outRgbi[1] = 0.10f; outRgbi[2] = 0.06f; outRgbi[3] = 5.4f * Math.max(0.6f, scale);
            }
            case MAT_EMIT_REDSTONE_LAMP -> {
                outRgbi[0] = 1.00f; outRgbi[1] = 0.62f; outRgbi[2] = 0.22f; outRgbi[3] = 7.4f * scale;
            }
            case MAT_EMIT_FROGLIGHT_OCHRE -> {
                outRgbi[0] = 1.00f; outRgbi[1] = 0.86f; outRgbi[2] = 0.44f; outRgbi[3] = 7.2f * scale;
            }
            case MAT_EMIT_FROGLIGHT_VERDANT -> {
                outRgbi[0] = 0.20f; outRgbi[1] = 1.00f; outRgbi[2] = 0.44f; outRgbi[3] = 7.2f * scale;
            }
            case MAT_EMIT_FROGLIGHT_PEARLESCENT -> {
                outRgbi[0] = 0.96f; outRgbi[1] = 0.38f; outRgbi[2] = 1.00f; outRgbi[3] = 7.2f * scale;
            }
            case MAT_EMIT_BEACON_ENDROD -> {
                outRgbi[0] = 0.84f; outRgbi[1] = 0.96f; outRgbi[2] = 1.00f; outRgbi[3] = 8.2f * scale;
            }
            case MAT_EMIT_PURPLE -> {
                outRgbi[0] = 0.72f; outRgbi[1] = 0.20f; outRgbi[2] = 1.00f; outRgbi[3] = 5.6f * Math.max(0.6f, scale);
            }
            case MAT_EMIT_COPPER_BULB -> {
                outRgbi[0] = 1.00f; outRgbi[1] = 0.58f; outRgbi[2] = 0.20f; outRgbi[3] = 6.8f * scale;
            }
            case MAT_EMIT_FIRE -> {
                outRgbi[0] = 1.00f; outRgbi[1] = 0.40f; outRgbi[2] = 0.08f; outRgbi[3] = 7.0f * scale;
            }
            case MAT_EMIT_PORTAL -> {
                outRgbi[0] = 0.68f; outRgbi[1] = 0.16f; outRgbi[2] = 1.00f; outRgbi[3] = 7.4f * Math.max(0.75f, scale);
            }
            default -> {
                // Any other mod or vanilla emissive block (lit furnace, candles, glow berries, etc.)
                outRgbi[0] = 1.00f; outRgbi[1] = 0.68f; outRgbi[2] = 0.32f; outRgbi[3] = 5.2f * scale;
            }
        }
    }

    /** Generates the built-in {@code block.properties} file used by Iridis RT. */
    public static String generateBlockProperties() {
        return """
            # Iridis RT — Semantic Apple Silicon Metal 4.0 Ray Tracing Material Map (Apache-2.0)

            # Water, Ice, Glass
            block.1 = minecraft:water minecraft:bubble_column minecraft:kelp minecraft:kelp_plant minecraft:seagrass minecraft:tall_seagrass
            block.2 = minecraft:ice minecraft:packed_ice minecraft:blue_ice minecraft:frosted_ice
            block.3 = minecraft:glass minecraft:glass_pane minecraft:tinted_glass
            block.4 = minecraft:white_stained_glass minecraft:orange_stained_glass minecraft:magenta_stained_glass minecraft:light_blue_stained_glass minecraft:yellow_stained_glass minecraft:lime_stained_glass minecraft:pink_stained_glass minecraft:gray_stained_glass minecraft:light_gray_stained_glass minecraft:cyan_stained_glass minecraft:purple_stained_glass minecraft:blue_stained_glass minecraft:brown_stained_glass minecraft:green_stained_glass minecraft:red_stained_glass minecraft:black_stained_glass minecraft:white_stained_glass_pane minecraft:orange_stained_glass_pane minecraft:magenta_stained_glass_pane minecraft:light_blue_stained_glass_pane minecraft:yellow_stained_glass_pane minecraft:lime_stained_glass_pane minecraft:pink_stained_glass_pane minecraft:gray_stained_glass_pane minecraft:light_gray_stained_glass_pane minecraft:cyan_stained_glass_pane minecraft:purple_stained_glass_pane minecraft:blue_stained_glass_pane minecraft:brown_stained_glass_pane minecraft:green_stained_glass_pane minecraft:red_stained_glass_pane minecraft:black_stained_glass_pane

            # Polished & Glossy Architectural Blocks
            block.5 = minecraft:polished_granite minecraft:polished_diorite minecraft:polished_andesite minecraft:polished_deepslate minecraft:polished_blackstone minecraft:polished_blackstone_bricks minecraft:polished_basalt minecraft:polished_tuff minecraft:smooth_stone minecraft:smooth_quartz minecraft:quartz_block minecraft:quartz_bricks minecraft:quartz_pillar minecraft:chiseled_quartz_block minecraft:prismarine_bricks minecraft:dark_prismarine minecraft:white_glazed_terracotta minecraft:orange_glazed_terracotta minecraft:magenta_glazed_terracotta minecraft:light_blue_glazed_terracotta minecraft:yellow_glazed_terracotta minecraft:lime_glazed_terracotta minecraft:pink_glazed_terracotta minecraft:gray_glazed_terracotta minecraft:light_gray_glazed_terracotta minecraft:cyan_glazed_terracotta minecraft:purple_glazed_terracotta minecraft:blue_glazed_terracotta minecraft:brown_glazed_terracotta minecraft:green_glazed_terracotta minecraft:red_glazed_terracotta minecraft:black_glazed_terracotta minecraft:calcite minecraft:purpur_block minecraft:purpur_pillar

            # Foliage & Vegetation (subsurface bounce + cutout shadows)
            block.6 = minecraft:oak_leaves minecraft:spruce_leaves minecraft:birch_leaves minecraft:jungle_leaves minecraft:acacia_leaves minecraft:dark_oak_leaves minecraft:mangrove_leaves minecraft:cherry_leaves minecraft:azalea_leaves minecraft:flowering_azalea_leaves minecraft:pale_oak_leaves minecraft:short_grass minecraft:tall_grass minecraft:fern minecraft:large_fern minecraft:vine minecraft:sugar_cane minecraft:lily_pad

            # High-Albedo Diffuse Bouncers
            block.7 = minecraft:snow minecraft:snow_block minecraft:powder_snow minecraft:sand minecraft:red_sand minecraft:sandstone minecraft:smooth_sandstone minecraft:white_concrete minecraft:white_wool
            block.8 = minecraft:slime_block minecraft:honey_block

            # Metals & Gems
            block.100 = minecraft:gold_block minecraft:raw_gold_block minecraft:gilded_blackstone minecraft:light_weighted_pressure_plate minecraft:bell
            block.101 = minecraft:iron_block minecraft:raw_iron_block minecraft:iron_bars minecraft:iron_door minecraft:iron_trapdoor minecraft:chain minecraft:anvil minecraft:chipped_anvil minecraft:damaged_anvil minecraft:cauldron minecraft:hopper minecraft:heavy_weighted_pressure_plate minecraft:lodestone minecraft:smithing_table
            block.102 = minecraft:copper_block minecraft:exposed_copper minecraft:weathered_copper minecraft:oxidized_copper minecraft:cut_copper minecraft:exposed_cut_copper minecraft:weathered_cut_copper minecraft:oxidized_cut_copper minecraft:waxed_copper_block minecraft:waxed_cut_copper minecraft:waxed_exposed_copper minecraft:waxed_weathered_copper minecraft:waxed_oxidized_copper minecraft:copper_grate minecraft:chiseled_copper minecraft:raw_copper_block minecraft:lightning_rod
            block.103 = minecraft:diamond_block minecraft:diamond_ore minecraft:deepslate_diamond_ore
            block.104 = minecraft:emerald_block minecraft:emerald_ore minecraft:deepslate_emerald_ore
            block.105 = minecraft:amethyst_block minecraft:budding_amethyst
            block.106 = minecraft:netherite_block minecraft:ancient_debris
            block.107 = minecraft:obsidian minecraft:blackstone minecraft:basalt
            block.108 = minecraft:lapis_block minecraft:lapis_ore minecraft:deepslate_lapis_ore

            # Colored Emissive Area Lights
            block.200 = minecraft:torch minecraft:wall_torch minecraft:campfire:lit=true
            block.201 = minecraft:lantern minecraft:jack_o_lantern
            block.202 = minecraft:soul_torch minecraft:soul_wall_torch minecraft:soul_lantern minecraft:soul_campfire:lit=true minecraft:soul_fire
            block.203 = minecraft:sea_lantern minecraft:conduit
            block.204 = minecraft:glowstone minecraft:shroomlight minecraft:ochre_froglight
            block.205 = minecraft:lava minecraft:magma_block
            block.206 = minecraft:redstone_torch:lit=true minecraft:redstone_wall_torch:lit=true minecraft:redstone_block minecraft:redstone_ore:lit=true minecraft:deepslate_redstone_ore:lit=true
            block.207 = minecraft:redstone_lamp:lit=true
            block.208 = minecraft:ochre_froglight
            block.209 = minecraft:verdant_froglight
            block.210 = minecraft:pearlescent_froglight
            block.211 = minecraft:beacon minecraft:end_rod
            block.212 = minecraft:crying_obsidian minecraft:amethyst_cluster minecraft:large_amethyst_bud minecraft:medium_amethyst_bud minecraft:respawn_anchor:charges=1 minecraft:respawn_anchor:charges=2 minecraft:respawn_anchor:charges=3 minecraft:respawn_anchor:charges=4
            block.213 = minecraft:copper_bulb:lit=true minecraft:exposed_copper_bulb:lit=true minecraft:weathered_copper_bulb:lit=true minecraft:oxidized_copper_bulb:lit=true minecraft:waxed_copper_bulb:lit=true minecraft:waxed_exposed_copper_bulb:lit=true minecraft:waxed_weathered_copper_bulb:lit=true minecraft:waxed_oxidized_copper_bulb:lit=true
            block.214 = minecraft:fire
            block.215 = minecraft:nether_portal minecraft:end_portal minecraft:end_gateway
            """;
    }
}
