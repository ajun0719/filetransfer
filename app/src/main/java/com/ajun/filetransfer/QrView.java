package com.ajun.filetransfer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.View;

import androidx.core.content.ContextCompat;

import com.google.zxing.common.BitMatrix;

/**
 * 直接绘制二维码。
 * 不用 ImageView 贴 Bitmap，是为了绕开 tint / alpha / 缩放这一堆容易出问题的环节：
 * 只要有 BitMatrix 就一定画得出来，暗色模式下也强制白底黑块，保证能扫。
 */
public class QrView extends View {

    private final Paint paint = new Paint();
    private BitMatrix matrix;
    private Drawable placeholder;
    private int placeholderColor;

    public QrView(Context context) {
        this(context, null);
    }

    public QrView(Context context, AttributeSet attrs) {
        super(context, attrs);
        paint.setAntiAlias(false);
        paint.setStyle(Paint.Style.FILL);
    }

    /** 没有二维码时显示的占位图（会按给定颜色染色）。 */
    public void setPlaceholder(int drawableRes, int color) {
        placeholderColor = color;
        try {
            placeholder = ContextCompat.getDrawable(getContext(), drawableRes);
        } catch (Exception ignored) {
            placeholder = null;
        }
        invalidate();
    }

    public void setMatrix(BitMatrix matrix) {
        this.matrix = matrix;
        invalidate();
    }

    public boolean hasMatrix() {
        return matrix != null;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        if (matrix == null) {
            drawPlaceholder(canvas, w, h);
            return;
        }

        // 强制白底：扫码识别依赖对比度，深色主题下也不能跟着变黑
        canvas.drawColor(Color.WHITE);

        int mw = matrix.getWidth();
        int mh = matrix.getHeight();
        if (mw <= 0 || mh <= 0) return;

        float scale = Math.min(w / (float) mw, h / (float) mh);
        float dx = (w - mw * scale) / 2f;
        float dy = (h - mh * scale) / 2f;

        paint.setColor(Color.BLACK);
        for (int y = 0; y < mh; y++) {
            for (int x = 0; x < mw; x++) {
                if (!matrix.get(x, y)) continue;
                // 多画 0.6px，避免相邻模块之间出现白缝影响识别
                canvas.drawRect(dx + x * scale, dy + y * scale,
                        dx + (x + 1) * scale + 0.6f, dy + (y + 1) * scale + 0.6f, paint);
            }
        }
    }

    private void drawPlaceholder(Canvas canvas, int w, int h) {
        if (placeholder == null) return;
        int size = Math.min(w, h) * 2 / 3;
        int left = (w - size) / 2;
        int top = (h - size) / 2;
        try {
            placeholder.setTint(placeholderColor);
        } catch (Exception ignored) {
        }
        placeholder.setAlpha(120);
        placeholder.setBounds(left, top, left + size, top + size);
        placeholder.draw(canvas);
    }
}
