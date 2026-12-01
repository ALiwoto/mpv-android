// mpv-android-changes::file
// Analyze a fixed-size grid on the GPU. No full-frame CPU readback or extra decode.
// OUTPUT is display-referred RGB, after HDR tone mapping and color management.
//!HOOK OUTPUT
//!BIND HOOKED
//!SAVE BURST_SAMPLES
//!WIDTH 64
//!HEIGHT 36
//!COMPONENTS 4
//!DESC Brightness guard: sample luminance and near-white coverage

vec4 hook() {
    // Four samples per cell reduce sensitivity to thin text, hair strands and
    // compression noise without scanning the full-resolution frame.
    vec2 offset = vec2(0.25 / 64.0, 0.25 / 36.0);
    vec3 rgb = (HOOKED_tex(HOOKED_pos + offset).rgb
              + HOOKED_tex(HOOKED_pos - offset).rgb
              + HOOKED_tex(HOOKED_pos + vec2(offset.x, -offset.y)).rgb
              + HOOKED_tex(HOOKED_pos + vec2(-offset.x, offset.y)).rgb) * 0.25;
    rgb = clamp(rgb, 0.0, 1.0);
    float luminance = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    float darkest = min(rgb.r, min(rgb.g, rgb.b));
    float brightest = max(rgb.r, max(rgb.g, rgb.b));
    return vec4(luminance, smoothstep(0.65, 0.93, darkest),
                smoothstep(0.87, 0.99, luminance), brightest - darkest);
}

//!HOOK OUTPUT
//!BIND BURST_SAMPLES
//!SAVE BURST_TILES
//!WIDTH 8
//!HEIGHT 6
//!COMPONENTS 4
//!DESC Brightness guard: measure distribution across 48 regions

vec4 hook() {
    vec2 tile = floor(BURST_SAMPLES_pos * vec2(8.0, 6.0));
    vec4 total = vec4(0.0);
    for (int y = 0; y < 6; y++) {
        for (int x = 0; x < 8; x++) {
            vec2 pos = (tile * vec2(8.0, 6.0) + vec2(x, y) + 0.5) / vec2(64.0, 36.0);
            total += BURST_SAMPLES_tex(pos);
        }
    }
    return total / 48.0;
}

//!HOOK OUTPUT
//!BIND BURST_TILES
//!SAVE BURST_DIM
//!WIDTH 1
//!HEIGHT 1
//!COMPONENTS 1
//!DESC Brightness guard: derive bounded whole-frame dimming

vec4 hook() {
    vec4 mean = vec4(0.0);
    float whiteSquared = 0.0;
    for (int y = 0; y < 6; y++) {
        for (int x = 0; x < 8; x++) {
            vec4 tile = BURST_TILES_tex((vec2(x, y) + 0.5) / vec2(8.0, 6.0));
            mean += tile;
            whiteSquared += tile.g * tile.g;
        }
    }
    mean /= 48.0;
    whiteSquared /= 48.0;
    // Effective bright area discounts a concentrated white object. The surplus
    // measures diffuse light outside solid near-white regions (clothes/walls).
    float area = mean.g * mean.g / max(whiteSquared, 0.000001);
    float surplus = area - mean.g;
    float exposure = 0.58 * smoothstep(0.64, 0.88, mean.r);
    float whiteout = 0.38 * smoothstep(0.30, 0.45, mean.g)
                         * smoothstep(0.40, 0.50, area);
    float glow = 0.28 * smoothstep(0.020, 0.032, mean.b)
                     * smoothstep(0.27, 0.35, mean.b / max(mean.g, 0.001))
                     * smoothstep(0.10, 0.16, surplus)
                     * (1.0 - smoothstep(0.13, 0.15, mean.a))
                     * smoothstep(0.28, 0.40, mean.r);
    // Diffuse, mildly colored light can be uncomfortable without clipping to
    // white. Keep this response weak and exclude concentrated or vivid objects.
    float haze = 0.08 * smoothstep(0.26, 0.29, surplus)
                     * smoothstep(0.12, 0.15, mean.a)
                     * (1.0 - smoothstep(0.18, 0.24, mean.a))
                     * smoothstep(0.28, 0.36, mean.r)
                     * (1.0 - smoothstep(0.08, 0.13, mean.g));
    // A small luminous colored source in a dark frame gets at most 5% dimming.
    // Pale faces/hair have comparable near-white and extreme-light coverage.
    float smallGlow = 0.05 * smoothstep(1.0, 1.5, mean.b / max(mean.g, 0.001))
                          * smoothstep(0.008, 0.020, mean.b)
                          * smoothstep(0.12, 0.18, mean.r)
                          * (1.0 - smoothstep(0.23, 0.32, mean.r));
    float opacity = max(max(exposure, whiteout), max(glow, max(haze, smallGlow)));
    return vec4(opacity, 0.0, 0.0, 1.0);
}

//!HOOK OUTPUT
//!BIND HOOKED
//!BIND BURST_DIM
//!DESC Brightness guard: neutral dimming overlay

vec4 hook() {
    vec4 color = HOOKED_tex(HOOKED_pos);
    // A neutral dark overlay preserves hue and cannot brighten existing shadows.
    // At maximum strength, 42% of the frame signal remains visible.
    color.rgb *= 1.0 - BURST_DIM_tex(vec2(0.5)).r;
    return color;
}
