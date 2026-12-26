package com.rox.controller;

/** Select only the backdrop pipeline; older devices still retain the chosen finish's rim. */
enum GlassRenderTier {
    AGSL_LIQUID, BLUR_FROSTED, LAYERED_FALLBACK;

    static GlassRenderTier resolve(int api, GlassFinish finish) {
        if (api >= 33 && finish == GlassFinish.LIQUID) return AGSL_LIQUID;
        if (api >= 31) return BLUR_FROSTED;
        return LAYERED_FALLBACK;
    }
}
