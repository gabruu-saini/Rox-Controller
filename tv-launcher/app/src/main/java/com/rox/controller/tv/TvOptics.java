package com.rox.controller.tv;

import android.annotation.TargetApi;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;

/** The render node contains only a crop of the shared wallpaper, never the host View. */
@TargetApi(31)
final class TvOptics {
    private final RenderNode node = new RenderNode("TV glass backdrop");
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF dst = new RectF();
    private final boolean lens;
    private final float density;
    private Bitmap recorded;

    TvOptics(boolean liquid, float density) {
        this.density = density;
        lens = liquid && Build.VERSION.SDK_INT >= 33;
    }

    void clearSource() {
        recorded = null;
        dst.setEmpty();
        node.discardDisplayList();
    }

    void draw(Canvas output, Bitmap sample, Rect bounds, float radius, float scale, float x, float y) {
        int w = bounds.width(), h = bounds.height();
        if (w != node.getWidth() || h != node.getHeight()) {
            node.setPosition(0, 0, w, h);
            float sigma = density * (lens ? 2.0f : 12f);
            RenderEffect blur = RenderEffect.createBlurEffect(sigma, sigma, Shader.TileMode.CLAMP);
            node.setRenderEffect(lens ? Lens.chain(w, h, radius, density, blur) : blur);
            android.util.Log.d("RoxTVGlass", lens ? "AGSL_LIQUID" : "BLUR_FROSTED");
            recorded = null;
        }
        if (!node.hasDisplayList() || recorded != sample || dst.left != x || dst.top != y) {
            dst.set(x, y, x + sample.getWidth() * scale, y + sample.getHeight() * scale);
            Canvas layer = node.beginRecording();
            try {
                layer.drawBitmap(sample, null, dst, paint);
            } finally {
                node.endRecording();
            }
            recorded = sample;
        }
        output.drawRenderNode(node);
    }

    @TargetApi(33)
    private static final class Lens {
        static RenderEffect chain(int w, int h, float radius, float dp, RenderEffect blur) {
            RuntimeShader shader = new RuntimeShader("""
                    uniform shader photo;
                    uniform float2 halfSize;
                    uniform float radius;
                    uniform float widthPx;
                    half4 main(float2 xy) {
                        float2 p = xy - halfSize;
                        float2 q = abs(p) - halfSize + radius;
                        float2 corner = max(q, float2(0.0));
                        float inside = radius - length(corner) - min(max(q.x, q.y), 0.0);
                        float rim = 1.0 - smoothstep(0.0, widthPx, inside);
                        if (rim <= 0.0) return photo.eval(xy);
                        float2 side = q.x > q.y ? float2(1,0) : float2(0,1);
                        float2 n = sign(p) * (length(corner) > 0.001 ? normalize(corner) : side);
                        float2 uv = xy - n * widthPx * rim * rim;
                        float3 c = photo.eval(uv).rgb;
                        c.r = photo.eval(uv + n * rim).r;
                        c.b = photo.eval(uv - n * rim).b;
                        float a = dot(n, float2(-0.55,-0.835));
                        float catchLight = pow(max(a,0.0),4.0) + 0.45 * pow(max(-a,0.0),5.0);
                        return half4(clamp(c + rim * (0.11 + 0.6 * catchLight), 0.0, 1.0), 1.0);
                    }
                    """);
            shader.setFloatUniform("halfSize", w / 2f, h / 2f);
            shader.setFloatUniform("radius", Math.min(radius, Math.min(w, h) / 2f));
            shader.setFloatUniform("widthPx", Math.min(12 * dp, Math.min(w, h) * .28f));
            return RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(shader, "photo"), blur);
        }
    }
}
