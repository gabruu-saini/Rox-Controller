package com.rox.controller;

import android.annotation.TargetApi;
import android.graphics.Canvas;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.util.Log;

/** API-specific implementation. The node contains just the scene and enclosing glass tints. */
@TargetApi(31)
final class GlassOptics {
    private final RenderNode node = new RenderNode("Rox backdrop sample");
    private final GlassRenderTier tier;
    private int x, y, sceneWidth, sceneHeight, underlay;
    private boolean logged;

    GlassOptics(GlassRenderTier tier, int w, int h, float top, float bottom, float density) {
        this.tier = tier;
        node.setPosition(0, 0, w, h);
        boolean lens = tier == GlassRenderTier.AGSL_LIQUID;
        float sigma = Math.min(density * (lens ? 2.4f : 15f), Math.min(w, h) * .28f);
        RenderEffect blur = RenderEffect.createBlurEffect(sigma, sigma, Shader.TileMode.CLAMP);
        node.setRenderEffect(lens ? Liquid.chain(blur, w, h, top, bottom, density) : blur);
    }

    void draw(Canvas out, AmbientBackdrop scene, int left, int top, int tint) {
        int w = scene.getBounds().width(), h = scene.getBounds().height();
        if (!node.hasDisplayList() || left != x || top != y || w != sceneWidth
                || h != sceneHeight || tint != underlay) {
            x = left;
            y = top;
            sceneWidth = w;
            sceneHeight = h;
            underlay = tint;
            Canvas proxy = node.beginRecording();
            try {
                proxy.translate(-left, -top);
                scene.draw(proxy);
                if (tint != 0) proxy.drawColor(tint);
            } finally {
                node.endRecording();
            }
        }
        out.drawRenderNode(node);
        if (BuildConfig.DEBUG && !logged) {
            Log.d("RoxGlass", "drawRenderNode tier=" + tier + " " + node.getWidth() + "x" + node.getHeight());
            logged = true;
        }
    }

    @TargetApi(33)
    private static final class Liquid {
        // Pixel coordinates. The closest rounded-box edge supplies the normal. Displacement,
        // dispersion and bevel energy all vanish at the inner boundary of the rim.
        private static final String SOURCE = """
                uniform shader scene;
                uniform float2 extent;
                uniform float2 radii;
                uniform float band;
                half4 main(float2 xy) {
                    float2 p = xy - extent;
                    float r = p.y < 0.0 ? radii.x : radii.y;
                    float2 q = abs(p) - extent + r;
                    float2 corner = max(q, float2(0.0));
                    float distanceIn = r - length(corner) - min(max(q.x, q.y), 0.0);
                    float2 side = q.x > q.y ? float2(1.0, 0.0) : float2(0.0, 1.0);
                    float2 normal = sign(p) * (length(corner) > 0.001 ? normalize(corner) : side);
                    float rim = 1.0 - smoothstep(0.0, band, distanceIn);
                    float bend = band * 0.92 * rim * rim;
                    float2 ray = xy - normal * bend;
                    float2 split = normal * min(1.5, 0.12 * bend);
                    float3 rgb = scene.eval(ray).rgb;
                    if (rim > 0.0) {
                        rgb.r = scene.eval(ray + split).r;
                        rgb.b = scene.eval(ray - split).b;
                    }
                    float luma = dot(rgb, float3(0.2126, 0.7152, 0.0722));
                    rgb = mix(float3(luma), rgb, 1.24);
                    float light = dot(normal, float2(-0.55, -0.835));
                    float shine = pow(max(light, 0.0), 4.0) + 0.52 * pow(max(-light, 0.0), 5.0);
                    float bevel = exp(-abs(distanceIn / band - 0.19) * 13.0);
                    rgb += rim * (0.035 + shine * (0.14 + 0.32 * bevel));
                    return half4(clamp(rgb, 0.0, 1.0), 1.0);
                }
                """;

        static RenderEffect chain(RenderEffect blur, int w, int h, float top, float bottom, float density) {
            RuntimeShader shader = new RuntimeShader(SOURCE);
            float limit = Math.min(w, h) * .5f;
            shader.setFloatUniform("extent", w * .5f, h * .5f);
            shader.setFloatUniform("radii", Math.min(limit, top), Math.min(limit, bottom));
            shader.setFloatUniform("band", Math.min(13f * density, limit * .65f));
            return RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(shader, "scene"), blur);
        }
    }
}
